package com.example.demo.iface.event;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.redisson.RedissonShutdownException;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamCreateGroupArgs;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamReadGroupArgs;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.in.CreateOrderUseCase;
import com.example.demo.application.contract.event.OrderCreatedOutboundEvent;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Driving Adapter] Redis Stream 消費者：負責接收秒殺訂單事件並落庫</b>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FlashSaleOrderConsumer {

	private final RedissonClient redissonClient;
	private final ObjectMapper objectMapper;
	private final CreateOrderUseCase createOrderUseCase; // 注入 Application Port

	private static final String STREAM_KEY = "stream:outbound:orders";
	private static final String GROUP_NAME = "order-service-group";

	// 每個微服務實例啟動時，產生唯一的消費者名稱，讓 Redis 可以追蹤誰拿了哪筆資料
	private final String consumerName = "instance-" + UUID.randomUUID().toString();

	// 建立一個專屬的背景執行緒來進行不斷的輪詢 (Polling)
	private final ExecutorService executorService = Executors.newSingleThreadExecutor();

	/**
	 * 監聽 Spring Boot 關閉事件 確保優雅停機，關閉背景消費執行緒，避免資源洩漏與連線錯誤
	 */
	@PreDestroy
	public void stopConsuming() {
		log.info("🛑 準備關閉 Redis Stream Consumer 背景執行緒...");
		if (executorService != null && !executorService.isShutdown()) {
			// 發送中斷訊號，打破 while (!Thread.currentThread().isInterrupted()) 迴圈
			executorService.shutdownNow();
		}
	}

	/**
	 * 監聽 Spring Boot 啟動完成事件 (ApplicationReadyEvent) 系統就緒後，開始啟動背景 Consumer
	 */
	@EventListener(ApplicationReadyEvent.class)
	public void startConsuming() {
		RStream<String, Object> stream = redissonClient.getStream(STREAM_KEY);

		// 1. 初始化 Consumer Group
		initConsumerGroup(stream);

		// 2. 啟動背景拉取任務
		executorService.submit(() -> {
			log.info("🚀 啟動 Redis Stream Consumer [{}]，開始監聽主題 [{}]", consumerName, STREAM_KEY);

			while (!Thread.currentThread().isInterrupted()) {
				try {
					// 使用新版 Redisson API：
					// neverDelivered() 等同於原生 Redis 的 ">" 符號，代表「只拿其他消費者都沒拿過的新訊息」
					// count(10) 代表一次最多拿 10 筆，timeout 代表如果沒有訊息就阻塞等待 2 秒
					StreamReadGroupArgs args = StreamReadGroupArgs.neverDelivered().count(10)
							.timeout(Duration.ofSeconds(2));

					Map<StreamMessageId, Map<String, Object>> messages = stream.readGroup(GROUP_NAME, consumerName,
							args);

					if (messages == null || messages.isEmpty()) {
						continue; // 沒有新訊息，繼續下一次迴圈
					}

					// 3. 處理每一筆收到的訊息
					for (Map.Entry<StreamMessageId, Map<String, Object>> entry : messages.entrySet()) {
						StreamMessageId messageId = entry.getKey();
						Map<String, Object> payloadMap = entry.getValue();

						processMessage(stream, messageId, payloadMap);
					}

				} catch (Exception e) {
					// [防禦強化] 攔截關機中斷訊號或 Redisson 關閉例外，安靜退出迴圈
					if (e instanceof InterruptedException || e instanceof RedissonShutdownException
							|| (e.getCause() != null && e.getCause() instanceof InterruptedException)
							|| Thread.currentThread().isInterrupted()) {

						log.info("🛑 收到關機中斷訊號，背景消費執行緒正在安全退出...");
						Thread.currentThread().interrupt(); // 恢復中斷標記
						break; // 安全跳出 while 迴圈
					}

					log.error("❌ 消費 Redis Stream 發生異常，暫停 1 秒後重試", e);
					sleep(1000);
				}
			}
		});
	}

	private void initConsumerGroup(RStream<String, Object> stream) {
		try {
			StreamCreateGroupArgs args = StreamCreateGroupArgs.name(GROUP_NAME).id(StreamMessageId.ALL).makeStream();

			stream.createGroup(args);
			log.info("成功初始化 Stream [{}] 與 Consumer Group [{}]", STREAM_KEY, GROUP_NAME);

		} catch (Exception e) {
			if (e.getMessage() != null && e.getMessage().contains("BUSYGROUP")) {
				log.debug("Consumer Group [{}] 已經存在，略過初始化步驟", GROUP_NAME);
			} else {
				throw new RuntimeException("初始化 Consumer Group 失敗", e);
			}
		}
	}

	private void processMessage(RStream<String, Object> stream, StreamMessageId messageId,
			Map<String, Object> payloadMap) {
		try {
			// 3.1 [反序列化]：將 Map 還原為我們的 OutboundEvent 契約物件
			OrderCreatedOutboundEvent event = objectMapper.convertValue(payloadMap, OrderCreatedOutboundEvent.class);
			log.info("收到秒殺建單事件：MessageID: [{}], EventID: [{}], User: [{}], Product: [{}]", messageId, event.eventId(),
					event.userId(), event.productId());

			// 3.2 [呼叫 Application Layer]：將事件交給 Use Case 進行實際的資料庫操作
			createOrderUseCase.process(event);

			// 3.3 [ACK 確認]：Use Case 沒有報錯 (代表 DB 寫入成功)，向 Redis 發出 ACK！
			stream.ack(GROUP_NAME, messageId);
			log.debug("MessageID [{}] 已成功 ACK", messageId);

		} catch (RedissonShutdownException e) {
			log.warn("⚠️ 系統正在關機，Redisson 連線已中斷，停止消費迴圈。");
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			log.error("處理建單事件失敗，MessageID [{}]: {}", messageId, e.getMessage(), e);
		}
	}

	private void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}