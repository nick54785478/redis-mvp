package com.example.demo.iface.event;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.redisson.RedissonShutdownException;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.PendingEntry;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.api.stream.StreamCreateGroupArgs;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamPendingRangeArgs;
import org.redisson.api.stream.StreamRangeArgs;
import org.redisson.api.stream.StreamReadGroupArgs;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.example.demo.application.contract.event.OrderCreatedOutboundEvent;
import com.example.demo.application.port.in.CreateOrderUseCase;
import com.example.demo.config.OrderStreamProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Driving Adapter] Redis Stream 消費者：負責接收秒殺訂單事件並落庫</b>
 * <p>
 * 具備三層生產級可靠消費與補償機制：
 * <ol>
 *   <li><b>第一層（BL-01 啟動恢復）</b>：採固定可預測的 {@code consumerName}，啟動時先以 {@code 0-0} 恢復自身未 ACK 的 PEL 訊息。</li>
 *   <li><b>第二層（BL-02 跨實例逾時搶佔）</b>：背景排程定期掃描群組 PEL，將超過 {@code claimMinIdleTime} 的逾時訊息透過 {@code XCLAIM} 認領重試。</li>
 *   <li><b>第三層（BL-03 重試上限與死信佇列）</b>：當訊息投遞次數超過 {@code maxRetries}，自動轉發至死信 Stream（{@code stream:dlq:orders}）並執行 {@code XACK} 清除 PEL。</li>
 * </ol>
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FlashSaleOrderConsumer {

	private final RedissonClient redissonClient;
	private final ObjectMapper objectMapper;
	private final CreateOrderUseCase createOrderUseCase;
	private final OrderStreamProperties properties;

	/** 穩定可預測的消費者名稱（於 PostConstruct 依組態或主機名稱解析） */
	private String consumerName;

	/** 記錄單筆訊息最近一次處理失敗原因，供轉入死信佇列時附帶診斷資訊 */
	private final Map<StreamMessageId, String> lastFailureReasons = new ConcurrentHashMap<>();

	/** 主消費長輪詢執行緒 */
	private final ExecutorService consumerExecutor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "order-stream-consumer");
		t.setDaemon(true);
		return t;
	});

	/** 背景 PEL 逾時補償與死信轉發排程執行緒 */
	private final ScheduledExecutorService recoveryScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "order-stream-recovery");
		t.setDaemon(true);
		return t;
	});

	/**
	 * 初始化固定消費者名稱
	 */
	@PostConstruct
	void initConsumerName() {
		this.consumerName = properties.resolveConsumerName();
	}

	/**
	 * 取得當前實例的固定消費者識別碼
	 *
	 * @return 固定消費者名稱
	 */
	public String getConsumerName() {
		if (consumerName == null) {
			initConsumerName();
		}
		return consumerName;
	}

	/**
	 * 監聽 Spring Boot 關閉事件，確保優雅停機並釋放所有背景消費與補償執行緒
	 */
	@PreDestroy
	public void stopConsuming() {
		log.info("🛑 準備關閉 Redis Stream Consumer [{}] 與補償排程執行緒...", getConsumerName());
		if (!recoveryScheduler.isShutdown()) {
			recoveryScheduler.shutdownNow();
		}
		if (!consumerExecutor.isShutdown()) {
			consumerExecutor.shutdownNow();
		}
	}

	/**
	 * 監聽 Spring Boot 啟動完成事件（{@link ApplicationReadyEvent}），依序執行：
	 * <ol>
	 *   <li>初始化 Consumer Group</li>
	 *   <li>執行第一層啟動恢復（讀取自身未 ACK 的 {@code 0-0} Pending 訊息）</li>
	 *   <li>啟動第二、三層背景逾時搶佔重試與死信補償排程</li>
	 *   <li>啟動主消費長輪詢迴圈（{@code >}）</li>
	 * </ol>
	 */
	@EventListener(ApplicationReadyEvent.class)
	public void startConsuming() {
		RStream<String, Object> stream = getOrderStream();
		initConsumerGroup(stream);

		if (!properties.isAutoStart()) {
			log.info("ℹ️ app.stream.order.auto-start=false，略過自動啟動背景消費迴圈（Consumer=[{}]）。", getConsumerName());
			return;
		}

		consumerExecutor.submit(() -> {
			log.info("🚀 啟動 Redis Stream Consumer [{}]，監聽主題 [{}]，群組 [{}]",
					getConsumerName(), properties.getStreamKey(), properties.getGroupName());

			// 第一層（BL-01）：進入新訊息迴圈前，先恢復自身上次未 ACK 的 Pending 訊息
			if (properties.isRecoveryEnabled()) {
				try {
					int recovered = recoverOwnPendingMessages();
					if (recovered > 0) {
						log.info("♻️ 啟動恢復完成：共處理 [{}] 筆自身殘留 Pending 訊息。", recovered);
					}
				} catch (Exception e) {
					if (isShutdownException(e)) {
						Thread.currentThread().interrupt();
						return;
					}
					log.error("❌ 啟動恢復自身 Pending 訊息失敗，後續交由背景補償排程接手", e);
				}

				// 啟動第二、三層（BL-02 & BL-03）：背景定期掃描逾時 PEL 並執行重試或轉入 DLQ
				long intervalMs = Math.max(100L, properties.getClaimInterval().toMillis());
				recoveryScheduler.scheduleWithFixedDelay(
						this::safeReclaimTimedOutPendingMessages,
						intervalMs,
						intervalMs,
						TimeUnit.MILLISECONDS);
			}

			// 主迴圈：長輪詢拉取從未投遞過的新訊息（">"）
			while (!Thread.currentThread().isInterrupted()) {
				try {
					StreamReadGroupArgs args = StreamReadGroupArgs.neverDelivered()
							.count(properties.getBatchSize())
							.timeout(properties.getPollTimeout());

					Map<StreamMessageId, Map<String, Object>> messages = stream.readGroup(
							properties.getGroupName(), getConsumerName(), args);

					if (messages == null || messages.isEmpty()) {
						continue;
					}

					for (Map.Entry<StreamMessageId, Map<String, Object>> entry : messages.entrySet()) {
						processMessage(stream, entry.getKey(), entry.getValue());
					}

				} catch (Exception e) {
					if (isShutdownException(e)) {
						log.info("🛑 收到關機中斷訊號，背景消費執行緒正在安全退出...");
						Thread.currentThread().interrupt();
						break;
					}

					log.error("❌ 消費 Redis Stream 發生異常，暫停 1 秒後重試", e);
					sleep(1000);
				}
			}
		});
	}

	/**
	 * <b>[第一層：BL-01] 啟動恢復自身未 ACK 的 Pending 訊息（從 {@code 0-0} 開始）</b>
	 * <p>
	 * 逐批推進游標（Cursor），確保每筆殘留訊息於啟動階段最多重試一次，避免毒藥訊息導致啟動無限迴圈；
	 * 若發現投遞次數已超過 {@code maxRetries}，則直接轉送死信佇列並 ACK。
	 * </p>
	 *
	 * @return 本次掃描並處理（成功重試或轉入 DLQ）的訊息總筆數
	 */
	public int recoverOwnPendingMessages() {
		RStream<String, Object> stream = getOrderStream();
		String group = properties.getGroupName();
		String consumer = getConsumerName();

		// 先查詢自身 Pending 的 deliveryCount 對照表，避免超過重試上限仍重複執行
		Map<StreamMessageId, PendingEntry> ownPendingMap = new LinkedHashMap<>();
		StreamPendingRangeArgs ownPendingArgs = StreamPendingRangeArgs.groupName(group)
				.startId(StreamMessageId.MIN)
				.endId(StreamMessageId.MAX)
				.count(properties.getBatchSize() * 10)
				.consumerName(consumer);
		List<PendingEntry> pendingEntries = stream.listPending(ownPendingArgs);
		if (pendingEntries != null) {
			for (PendingEntry entry : pendingEntries) {
				ownPendingMap.put(entry.getId(), entry);
			}
		}

		StreamMessageId cursor = StreamMessageId.ALL; // 等同原生 Redis "0-0"
		int processedCount = 0;

		while (!Thread.currentThread().isInterrupted()) {
			StreamReadGroupArgs args = StreamReadGroupArgs.greaterThan(cursor).count(properties.getBatchSize());
			Map<StreamMessageId, Map<String, Object>> pendingMessages = stream.readGroup(group, consumer, args);

			if (pendingMessages == null || pendingMessages.isEmpty()) {
				break;
			}

			for (Map.Entry<StreamMessageId, Map<String, Object>> entry : pendingMessages.entrySet()) {
				StreamMessageId messageId = entry.getKey();
				Map<String, Object> payloadMap = entry.getValue();
				cursor = messageId; // 推進游標，避免失敗訊息在啟動階段死循環

				PendingEntry pendingMeta = ownPendingMap.get(messageId);
				long deliveryCount = pendingMeta != null ? pendingMeta.getDeliveryCount() : 1L;

				if (deliveryCount > properties.getMaxRetries()) {
					moveToDlqAndAck(stream, messageId, consumer, deliveryCount, payloadMap,
							lastFailureReasons.getOrDefault(messageId, "啟動恢復檢出超過最大重試次數"));
					processedCount++;
					continue;
				}

				log.info("♻️ [BL-01 啟動恢復] 重新處理自身 Pending 訊息: MessageID=[{}], DeliveryCount=[{}]",
						messageId, deliveryCount);
				if (processMessage(stream, messageId, payloadMap)) {
					processedCount++;
				}
			}
		}

		return processedCount;
	}

	/**
	 * <b>[第二、三層：BL-02 & BL-03] 掃描群組逾時 Pending 訊息並執行跨實例搶佔重試或轉發死信佇列</b>
	 * <p>
	 * 透過 {@code XPENDING} 找出群組內所有閒置超過 {@code claimMinIdleTime} 的 Pending 項目：
	 * <ul>
	 *   <li>若 {@code deliveryCount > maxRetries}：判定為無法自動恢復之毒藥訊息，轉發至 {@code dlqStreamKey} 並對原 Stream 發出 {@code XACK}。</li>
	 *   <li>否則透過 {@code XCLAIM} 搶佔給當前實例並重試落庫，成功即發送 {@code XACK}。</li>
	 * </ul>
	 * </p>
	 *
	 * @return 本次掃描完成處理（重試成功或轉入 DLQ）的訊息總筆數
	 */
	public int reclaimTimedOutPendingMessages() {
		RStream<String, Object> stream = getOrderStream();
		String group = properties.getGroupName();
		String consumer = getConsumerName();
		long minIdleMs = properties.getClaimMinIdleTime().toMillis();

		StreamPendingRangeArgs timedOutArgs = StreamPendingRangeArgs.groupName(group)
				.startId(StreamMessageId.MIN)
				.endId(StreamMessageId.MAX)
				.count(properties.getBatchSize())
				.idleTime(properties.getClaimMinIdleTime());
		List<PendingEntry> timedOutEntries = stream.listPending(timedOutArgs);

		if (timedOutEntries == null || timedOutEntries.isEmpty()) {
			return 0;
		}

		int handledCount = 0;
		for (PendingEntry entry : timedOutEntries) {
			StreamMessageId messageId = entry.getId();
			long deliveryCount = entry.getDeliveryCount();

			// 第三層（BL-03）：已達最大重試次數上限 -> 轉入死信佇列並 ACK 清除 PEL
			if (deliveryCount > properties.getMaxRetries()) {
				Map<StreamMessageId, Map<String, Object>> rangeResult = stream
						.range(StreamRangeArgs.startId(messageId).endId(messageId).count(1));
				Map<String, Object> originalPayload = (rangeResult != null) ? rangeResult.get(messageId) : null;
				String reason = lastFailureReasons.getOrDefault(messageId,
						"超過最大重試次數上限 (maxRetries=" + properties.getMaxRetries() + ")");

				moveToDlqAndAck(stream, messageId, entry.getConsumerName(), deliveryCount, originalPayload, reason);
				handledCount++;
				continue;
			}

			// 第二層（BL-02）：跨實例逾時搶佔（XCLAIM 會原子性移轉所有權並將 deliveryCount + 1）
			Map<StreamMessageId, Map<String, Object>> claimed = stream.claim(
					group, consumer, minIdleMs, TimeUnit.MILLISECONDS, messageId);

			if (claimed == null || claimed.isEmpty()) {
				// 已被其他存活實例搶先認領或已不存在
				continue;
			}

			Map<String, Object> payloadMap = claimed.get(messageId);
			log.warn("🔄 [BL-02 逾時搶佔重試] 認領自 Consumer [{}] 的逾時訊息: MessageID=[{}], 原投遞次數=[{}], 閒置=[{} ms]",
					entry.getConsumerName(), messageId, deliveryCount, entry.getIdleTime());

			if (processMessage(stream, messageId, payloadMap)) {
				handledCount++;
			}
		}

		return handledCount;
	}

	private void safeReclaimTimedOutPendingMessages() {
		try {
			reclaimTimedOutPendingMessages();
		} catch (Exception e) {
			if (isShutdownException(e)) {
				Thread.currentThread().interrupt();
				return;
			}
			log.error("❌ 背景 PEL 補償排程執行異常", e);
		}
	}

	private void initConsumerGroup(RStream<String, Object> stream) {
		try {
			StreamCreateGroupArgs args = StreamCreateGroupArgs.name(properties.getGroupName())
					.id(StreamMessageId.ALL)
					.makeStream();
			stream.createGroup(args);
			log.info("成功初始化 Stream [{}] 與 Consumer Group [{}]", properties.getStreamKey(), properties.getGroupName());
		} catch (Exception e) {
			if (e.getMessage() != null && e.getMessage().contains("BUSYGROUP")) {
				log.debug("Consumer Group [{}] 已經存在，略過初始化步驟", properties.getGroupName());
			} else {
				throw new RuntimeException("初始化 Consumer Group 失敗", e);
			}
		}
	}

	private boolean processMessage(RStream<String, Object> stream, StreamMessageId messageId,
			Map<String, Object> payloadMap) {
		try {
			if (payloadMap == null || payloadMap.isEmpty()) {
				throw new IllegalArgumentException("事件 Payload 為空");
			}

			// 1. 反序列化並驗證契約必填欄位（攔截毒藥訊息）
			OrderCreatedOutboundEvent event = objectMapper.convertValue(payloadMap, OrderCreatedOutboundEvent.class);
			if (event == null || event.eventId() == null || event.userId() == null || event.userId().isBlank()
					|| event.productId() == null || event.productId().isBlank()) {
				throw new IllegalArgumentException("建單事件缺少必要欄位 (eventId / userId / productId)");
			}

			log.info("收到秒殺建單事件：MessageID: [{}], EventID: [{}], User: [{}], Product: [{}]",
					messageId, event.eventId(), event.userId(), event.productId());

			// 2. 交給 Application UseCase 進行冪等落庫
			createOrderUseCase.process(event);

			// 3. 寫入成功後手動發送 ACK，移出 PEL
			stream.ack(properties.getGroupName(), messageId);
			lastFailureReasons.remove(messageId);
			log.debug("MessageID [{}] 已成功 ACK", messageId);
			return true;

		} catch (RedissonShutdownException e) {
			log.warn("⚠️ 系統正在關機，Redisson 連線已中斷，停止消費迴圈。");
			Thread.currentThread().interrupt();
			return false;
		} catch (Exception e) {
			recordFailureReason(messageId, e);
			log.error("處理建單事件失敗（保留於 PEL 等待重試），MessageID [{}]: {}", messageId, e.getMessage(), e);
			return false;
		}
	}

	/**
	 * <b>[第三層：BL-03] 將超過最大重試次數的毒藥訊息轉發至死信 Stream 並執行原群組 XACK</b>
	 */
	@SuppressWarnings("unchecked")
	private void moveToDlqAndAck(
			RStream<String, Object> originStream,
			StreamMessageId originalMessageId,
			String originalConsumer,
			long deliveryCount,
			Map<String, Object> originalPayload,
			String errorReason) {
		RStream<String, Object> dlqStream = redissonClient.getStream(properties.getDlqStreamKey());

		Map<String, Object> dlqEntry = new LinkedHashMap<>();
		dlqEntry.put("originalStream", properties.getStreamKey());
		dlqEntry.put("originalGroup", properties.getGroupName());
		dlqEntry.put("originalMessageId", originalMessageId.toString());
		dlqEntry.put("originalConsumer", originalConsumer != null ? originalConsumer : "unknown");
		dlqEntry.put("deliveryCount", String.valueOf(deliveryCount));
		dlqEntry.put("errorReason", errorReason != null ? errorReason : "unknown");
		dlqEntry.put("failedAt", Instant.now().toString());
		dlqEntry.put("payloadJson", serializePayloadSafely(originalPayload));

		StreamAddArgs<String, Object> dlqAddArgs = (StreamAddArgs<String, Object>) StreamAddArgs
				.entries(dlqEntry)
				.trimNonStrict()
				.maxLen(properties.getDlqMaxLen());

		StreamMessageId dlqMessageId = dlqStream.add(dlqAddArgs);

		// 死信寫入成功後，對原 Stream 發出 XACK 清除 PEL，防止 PEL 無限膨脹
		originStream.ack(properties.getGroupName(), originalMessageId);
		lastFailureReasons.remove(originalMessageId);

		log.error("☠️ [BL-03 死信告警] 訊息重試已達上限，已轉發至死信佇列 [{}] (DLQ_ID=[{}]) 並清除原 PEL！"
				+ " OriginalMessageID=[{}], DeliveryCount=[{}], Reason=[{}]",
				properties.getDlqStreamKey(), dlqMessageId, originalMessageId, deliveryCount, errorReason);
	}

	private String serializePayloadSafely(Map<String, Object> payload) {
		if (payload == null) {
			return "{}";
		}
		try {
			return objectMapper.writeValueAsString(payload);
		} catch (Exception e) {
			return payload.toString();
		}
	}

	private void recordFailureReason(StreamMessageId messageId, Exception e) {
		if (lastFailureReasons.size() > 1000) {
			lastFailureReasons.clear();
		}
		String summary = e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "no message");
		lastFailureReasons.put(messageId, summary);
	}

	private RStream<String, Object> getOrderStream() {
		return redissonClient.getStream(properties.getStreamKey());
	}

	private boolean isShutdownException(Exception e) {
		return e instanceof InterruptedException
				|| e instanceof RedissonShutdownException
				|| (e.getCause() != null && e.getCause() instanceof InterruptedException)
				|| Thread.currentThread().isInterrupted();
	}

	private void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
