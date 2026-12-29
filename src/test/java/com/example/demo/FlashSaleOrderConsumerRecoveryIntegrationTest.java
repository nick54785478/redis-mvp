package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.api.stream.StreamCreateGroupArgs;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamRangeArgs;
import org.redisson.api.stream.StreamReadGroupArgs;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import com.example.demo.application.contract.command.PublishOutboundEventCommand;
import com.example.demo.application.contract.event.OrderCreatedOutboundEvent;
import com.example.demo.application.port.in.CreateOrderUseCase;
import com.example.demo.application.port.out.StreamEventPublisherPort;
import com.example.demo.config.OrderStreamProperties;
import com.example.demo.iface.event.FlashSaleOrderConsumer;
import com.example.demo.infra.persistence.order.repository.OrderJpaRepository;

/**
 * <b>[Integration Test] Redis Stream 三層可靠消費、PEL 補償重試與死信佇列（DLQ）整合測試</b>
 * <p>
 * 驗證 Backlog BL-01（固定 Consumer 名稱 + 啟動恢復 0-0）、BL-02（跨實例逾時搶佔重試）
 * 與 BL-03（最大重試上限 + 死信佇列轉發與原 PEL 清除）。
 * </p>
 */
@SpringBootTest
@TestPropertySource(properties = {
		"app.stream.order.stream-key=stream:test:recovery:orders",
		"app.stream.order.dlq-stream-key=stream:test:recovery:dlq",
		"app.stream.order.group-name=test-recovery-group",
		"app.stream.order.consumer-name=test-fixed-consumer-01",
		"app.stream.order.claim-min-idle-time=300ms",
		"app.stream.order.claim-interval=60s",
		"app.stream.order.max-retries=2",
		"app.stream.order.auto-start=false"
})
class FlashSaleOrderConsumerRecoveryIntegrationTest {

	private static final String TEST_STREAM_KEY = "stream:test:recovery:orders";
	private static final String TEST_DLQ_KEY = "stream:test:recovery:dlq";
	private static final String TEST_GROUP = "test-recovery-group";

	@Autowired
	private FlashSaleOrderConsumer consumer;

	@Autowired
	private StreamEventPublisherPort streamPublisher;

	@Autowired
	private CreateOrderUseCase createOrderUseCase;

	@Autowired
	private OrderJpaRepository orderJpaRepository;

	@Autowired
	private RedissonClient redissonClient;

	@BeforeEach
	void setUp() {
		orderJpaRepository.deleteAll();
		redissonClient.getKeys().delete(TEST_STREAM_KEY, TEST_DLQ_KEY);
		RStream<String, Object> stream = redissonClient.getStream(TEST_STREAM_KEY);
		stream.createGroup(StreamCreateGroupArgs.name(TEST_GROUP).id(StreamMessageId.ALL).makeStream());
	}

	@AfterEach
	void tearDown() {
		redissonClient.getKeys().delete(TEST_STREAM_KEY, TEST_DLQ_KEY);
	}

	/**
	 * <p><b>Feature:</b> BL-01 固定 Consumer 名稱與啟動恢復（0-0）</p>
	 * <p><b>Scenario:</b> 同實例消費中斷未 ACK 殘留於 PEL，重啟恢復後應自動落庫並清除 PEL</p>
	 * <ul>
	 *   <li><b>Given</b> 消費者具固定名稱 {@code test-fixed-consumer-01}，且有一筆有效訂單事件已投遞給該消費者但尚未 ACK</li>
	 *   <li><b>When</b> 觸發啟動恢復方法 {@code recoverOwnPendingMessages()}（讀取 {@code 0-0}）</li>
	 *   <li><b>Then</b> 該筆殘留訊息應成功寫入 MySQL 並發出 {@code XACK}，群組 PEL 總數歸零</li>
	 * </ul>
	 */
	@Test
	void givenOwnUnackedPendingMessage_whenRecoverOnStartup_thenOrderPersistedAndPelCleared() {
		// Given: 驗證固定名稱與預設自動命名穩定性
		assertEquals("test-fixed-consumer-01", consumer.getConsumerName());
		OrderStreamProperties defaultProps = new OrderStreamProperties();
		defaultProps.setApplicationName("watch-dog-module");
		assertEquals(defaultProps.resolveConsumerName(), defaultProps.resolveConsumerName(),
				"預設自動解析之 Consumer 名稱在同主機上應穩定一致");
		assertTrue(defaultProps.resolveConsumerName().startsWith("watch-dog-module-"));

		UUID eventId = UUID.randomUUID();
		OrderCreatedOutboundEvent event = new OrderCreatedOutboundEvent(
				eventId, "FlashSaleOrderCreated", "TENANT-DEFAULT", Instant.now(), "USER-BL01", "PROD-BL01");
		streamPublisher.publish(new PublishOutboundEventCommand<>(TEST_STREAM_KEY, event, 1000));

		// 模擬同實例先讀取訊息但尚未 ACK 即當機
		RStream<String, Object> stream = redissonClient.getStream(TEST_STREAM_KEY);
		Map<StreamMessageId, Map<String, Object>> delivered = stream.readGroup(
				TEST_GROUP, consumer.getConsumerName(), StreamReadGroupArgs.neverDelivered().count(1));
		assertEquals(1, delivered.size());
		assertEquals(1L, stream.getPendingInfo(TEST_GROUP).getTotal(), "模擬當機後 PEL 應殘留 1 筆");
		assertFalse(orderJpaRepository.existsBySourceEventId(eventId));

		// When: 模擬同實例重啟並執行第一層啟動恢復 (0-0)
		int recovered = consumer.recoverOwnPendingMessages();

		// Then
		assertEquals(1, recovered, "啟動恢復應成功處理 1 筆自身 Pending 訊息");
		assertTrue(orderJpaRepository.existsBySourceEventId(eventId), "訂單應已成功落庫至 MySQL");
		assertEquals(0L, stream.getPendingInfo(TEST_GROUP).getTotal(), "ACK 後群組 PEL 應歸零");
	}

	/**
	 * <p><b>Feature:</b> BL-02 跨實例逾時搶佔重試（XPENDING + XCLAIM）</p>
	 * <p><b>Scenario:</b> 已下線實例殘留未 ACK 訊息，超過閒置門檻後由存活實例搶佔重試並落庫</p>
	 * <ul>
	 *   <li><b>Given</b> 另一個已下線實例 {@code dead-instance-99} 讀取 1 筆有效事件但未 ACK</li>
	 *   <li><b>When</b> 未逾時前掃描應略過；超過 {@code claimMinIdleTime (300ms)} 後執行 {@code reclaimTimedOutPendingMessages()}</li>
	 *   <li><b>Then</b> 存活實例應成功搶佔該訊息、落庫至 MySQL 並完成 {@code XACK}，PEL 歸零</li>
	 * </ul>
	 */
	@Test
	void givenDeadConsumerPendingMessage_whenIdleTimeExceeded_thenReclaimedProcessedAndAcked() throws Exception {
		// Given
		UUID eventId = UUID.randomUUID();
		OrderCreatedOutboundEvent event = new OrderCreatedOutboundEvent(
				eventId, "FlashSaleOrderCreated", "TENANT-DEFAULT", Instant.now(), "USER-BL02", "PROD-BL02");
		streamPublisher.publish(new PublishOutboundEventCommand<>(TEST_STREAM_KEY, event, 1000));

		RStream<String, Object> stream = redissonClient.getStream(TEST_STREAM_KEY);
		Map<StreamMessageId, Map<String, Object>> delivered = stream.readGroup(
				TEST_GROUP, "dead-instance-99", StreamReadGroupArgs.neverDelivered().count(1));
		assertEquals(1, delivered.size());
		assertEquals(1L, stream.getPendingInfo(TEST_GROUP).getTotal());

		// 未超過 minIdleTime 前不應搶佔
		assertEquals(0, consumer.reclaimTimedOutPendingMessages(), "未逾時前不應提早搶佔其他實例的處理中訊息");

		// When: 等待超過 300ms 閒置門檻後觸發背景補償掃描
		Thread.sleep(360);
		int reclaimed = consumer.reclaimTimedOutPendingMessages();

		// Then
		assertEquals(1, reclaimed, "逾時後應成功搶佔並處理 1 筆訊息");
		assertTrue(orderJpaRepository.existsBySourceEventId(eventId), "搶佔重試後訂單應成功寫入 MySQL");
		assertEquals(0L, stream.getPendingInfo(TEST_GROUP).getTotal(), "處理成功並 ACK 後 PEL 應歸零");
	}

	/**
	 * <p><b>Feature:</b> BL-02 與消費端冪等性結合（DB 已落庫但 ACK 前當機）</p>
	 * <p><b>Scenario:</b> 訂單已落庫但原實例未發出 ACK，搶佔重試時應由冪等檢查幽靈放行並清除 PEL</p>
	 * <ul>
	 *   <li><b>Given</b> 訂單已透過 {@code CreateOrderUseCase} 寫入 MySQL，但對應 Stream 訊息仍滯留於其他實例 PEL</li>
	 *   <li><b>When</b> 超過閒置門檻後觸發 {@code reclaimTimedOutPendingMessages()}</li>
	 *   <li><b>Then</b> 冪等攔截不拋異常、順利完成 {@code XACK}，MySQL 維持僅 1 筆訂單且 PEL 歸零</li>
	 * </ul>
	 */
	@Test
	void givenAlreadyPersistedOrderWithUnackedMessage_whenReclaimed_thenIdempotentAckWithoutDuplicateOrder()
			throws Exception {
		// Given
		UUID eventId = UUID.randomUUID();
		OrderCreatedOutboundEvent event = new OrderCreatedOutboundEvent(
				eventId, "FlashSaleOrderCreated", "TENANT-DEFAULT", Instant.now(), "USER-IDEM", "PROD-IDEM");
		streamPublisher.publish(new PublishOutboundEventCommand<>(TEST_STREAM_KEY, event, 1000));

		// 先模擬已寫入 DB，但消費端未發 ACK 即崩潰
		createOrderUseCase.process(event);
		RStream<String, Object> stream = redissonClient.getStream(TEST_STREAM_KEY);
		stream.readGroup(TEST_GROUP, "crashed-after-commit", StreamReadGroupArgs.neverDelivered().count(1));
		assertEquals(1L, orderJpaRepository.countByProductId("PROD-IDEM"));

		// When
		Thread.sleep(360);
		int reclaimed = consumer.reclaimTimedOutPendingMessages();

		// Then
		assertEquals(1, reclaimed);
		assertEquals(1L, orderJpaRepository.countByProductId("PROD-IDEM"), "冪等防重應保證 MySQL 不會產生重複訂單");
		assertEquals(0L, stream.getPendingInfo(TEST_GROUP).getTotal(), "幽靈處理完成後應成功 ACK 清除 PEL");
	}

	/**
	 * <p><b>Feature:</b> BL-03 最大重試次數上限與死信佇列（Dead Letter Queue, DLQ）</p>
	 * <p><b>Scenario:</b> 永久性異常的毒藥訊息重試超過 {@code maxRetries (2)} 次後，應轉發至 DLQ 並清除原 PEL</p>
	 * <ul>
	 *   <li><b>Given</b> Stream 收到 1 筆缺少必填欄位的毒藥訊息並由消費者讀取失敗（{@code deliveryCount = 1}）</li>
	 *   <li><b>When</b> 歷經 2 次逾時重試皆失敗（{@code deliveryCount} 達 3 > {@code maxRetries=2}），再執行補償掃描</li>
	 *   <li><b>Then</b> 毒藥訊息自動寫入 {@code stream:test:recovery:dlq}（附原 MessageID、投遞次數、錯誤原因與 Payload），
	 *       並對原群組發出 {@code XACK} 使 PEL 精準歸零</li>
	 * </ul>
	 */
	@Test
	void givenPoisonPillMessage_whenMaxRetriesExceeded_thenRoutedToDlqAndOriginalPelCleared() throws Exception {
		// Given: 直接寫入一筆缺少必填欄位的毒藥訊息
		RStream<String, Object> originStream = redissonClient.getStream(TEST_STREAM_KEY);
		RStream<String, Object> dlqStream = redissonClient.getStream(TEST_DLQ_KEY);

		Map<String, Object> poisonPayload = Map.of("corruptedField", "POISON-DATA-999");
		StreamMessageId poisonId = originStream.add(StreamAddArgs.entries(poisonPayload));

		// 初次投遞給消費者失敗（deliveryCount = 1）
		originStream.readGroup(TEST_GROUP, "dead-instance-88", StreamReadGroupArgs.neverDelivered().count(1));
		assertEquals(1L, originStream.getPendingInfo(TEST_GROUP).getTotal());

		// When: 第 1 次逾時重試 (deliveryCount: 1 -> 2，失敗仍留在 PEL)
		Thread.sleep(360);
		assertEquals(0, consumer.reclaimTimedOutPendingMessages());
		assertEquals(0L, dlqStream.size(), "第 1 次重試尚未超過上限，不應進入 DLQ");

		// When: 第 2 次逾時重試 (deliveryCount: 2 -> 3，失敗仍留在 PEL)
		Thread.sleep(360);
		assertEquals(0, consumer.reclaimTimedOutPendingMessages());
		assertEquals(0L, dlqStream.size(), "第 2 次重試剛達最後一次嘗試，待下輪判定超過上限");

		// When: 第 3 次掃描偵測 deliveryCount (3) > maxRetries (2) -> 轉送 DLQ 並 XACK
		Thread.sleep(360);
		int movedToDlq = consumer.reclaimTimedOutPendingMessages();

		// Then
		assertEquals(1, movedToDlq, "超過重試上限應完成 1 筆死信轉發");
		assertEquals(0L, originStream.getPendingInfo(TEST_GROUP).getTotal(), "轉入 DLQ 後原群組 PEL 必須歸零");
		assertEquals(1L, dlqStream.size(), "死信 Stream 應精準收到 1 筆紀錄");

		Map<StreamMessageId, Map<String, Object>> dlqEntries = dlqStream
				.range(StreamRangeArgs.startId(StreamMessageId.MIN).endId(StreamMessageId.MAX).count(10));
		Map<String, Object> dlqRecord = dlqEntries.values().iterator().next();
		assertEquals(poisonId.toString(), dlqRecord.get("originalMessageId"));
		assertEquals("3", dlqRecord.get("deliveryCount"));
		assertNotNull(dlqRecord.get("errorReason"));
		assertTrue(dlqRecord.get("payloadJson").toString().contains("POISON-DATA-999"));
	}
}
