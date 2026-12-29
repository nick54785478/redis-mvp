package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.PendingEntry;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamPendingRangeArgs;
import org.redisson.api.stream.StreamRangeArgs;
import org.redisson.api.stream.StreamReadGroupArgs;

import com.example.demo.application.contract.event.OrderCreatedOutboundEvent;
import com.example.demo.application.port.in.CreateOrderUseCase;
import com.example.demo.config.OrderStreamProperties;
import com.example.demo.iface.event.FlashSaleOrderConsumer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * <b>[Unit Test] FlashSaleOrderConsumer 三層重試與 DLQ 邏輯單元測試（無外部依賴）</b>
 */
class FlashSaleOrderConsumerRecoveryUnitTest {

	private RedissonClient redissonClient;
	private RStream<Object, Object> originStream;
	private RStream<Object, Object> dlqStream;
	private CreateOrderUseCase createOrderUseCase;
	private OrderStreamProperties properties;
	private FlashSaleOrderConsumer consumer;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		redissonClient = mock(RedissonClient.class);
		originStream = mock(RStream.class);
		dlqStream = mock(RStream.class);
		createOrderUseCase = mock(CreateOrderUseCase.class);

		properties = new OrderStreamProperties();
		properties.setApplicationName("watch-dog-module");
		properties.setStreamKey("stream:outbound:orders");
		properties.setDlqStreamKey("stream:dlq:orders");
		properties.setGroupName("order-service-group");
		properties.setConsumerName("fixed-pod-01");
		properties.setClaimMinIdleTime(Duration.ofSeconds(30));
		properties.setMaxRetries(3);

		when(redissonClient.getStream("stream:outbound:orders")).thenReturn(originStream);
		when(redissonClient.getStream("stream:dlq:orders")).thenReturn(dlqStream);

		ObjectMapper mapper = new ObjectMapper();
		mapper.registerModule(new JavaTimeModule());

		consumer = new FlashSaleOrderConsumer(redissonClient, mapper, createOrderUseCase, properties);
	}

	/**
	 * <p><b>Feature:</b> BL-01 固定 Consumer 名稱與啟動恢復（0-0）</p>
	 * <p><b>Scenario:</b> 啟動恢復成功處理自身未 ACK 訊息並推進游標跳出迴圈</p>
	 * <ul>
	 *   <li><b>Given</b> 消費者具穩定固定名稱 {@code fixed-pod-01}，且自身 PEL 含 1 筆有效建單事件</li>
	 *   <li><b>When</b> 呼叫 {@code recoverOwnPendingMessages()}</li>
	 *   <li><b>Then</b> 呼叫 {@code CreateOrderUseCase.process} 1 次並發出 {@code XACK}</li>
	 * </ul>
	 */
	@Test
	void givenOwnPendingEvent_whenRecoverOwnPendingMessages_thenProcessedAndAcked() {
		// Given
		assertEquals("fixed-pod-01", consumer.getConsumerName());
		StreamMessageId msgId = new StreamMessageId(1000L, 0L);
		Map<Object, Object> payload = validPayloadMap(UUID.randomUUID(), "USER-1", "PROD-1");

		when(originStream.listPending(any(StreamPendingRangeArgs.class)))
				.thenReturn(List.of(new PendingEntry(msgId, "fixed-pod-01", 5000L, 1L)));
		when(originStream.readGroup(eq("order-service-group"), eq("fixed-pod-01"), any(StreamReadGroupArgs.class)))
				.thenReturn(Map.of(msgId, payload))
				.thenReturn(Collections.emptyMap());

		// When
		int count = consumer.recoverOwnPendingMessages();

		// Then
		assertEquals(1, count);
		verify(createOrderUseCase, times(1)).process(any(OrderCreatedOutboundEvent.class));
		verify(originStream, times(1)).ack("order-service-group", msgId);
	}

	/**
	 * <p><b>Feature:</b> BL-02 跨實例逾時搶佔重試</p>
	 * <p><b>Scenario:</b> 偵測到其他已下線實例的逾時 Pending 訊息（未超過重試上限），應搶佔並成功落庫 ACK</p>
	 * <ul>
	 *   <li><b>Given</b> 群組 PEL 存在 1 筆屬於 {@code dead-pod-99} 且 {@code deliveryCount = 2 <= maxRetries(3)} 的逾時訊息</li>
	 *   <li><b>When</b> 呼叫 {@code reclaimTimedOutPendingMessages()}</li>
	 *   <li><b>Then</b> 透過 {@code XCLAIM} 搶佔給 {@code fixed-pod-01}、呼叫 UseCase 並執行 {@code XACK}</li>
	 * </ul>
	 */
	@Test
	void givenTimedOutPendingWithinRetryLimit_whenReclaim_thenClaimedProcessedAndAcked() {
		// Given
		StreamMessageId msgId = new StreamMessageId(2000L, 0L);
		Map<Object, Object> payload = validPayloadMap(UUID.randomUUID(), "USER-2", "PROD-2");

		when(originStream.listPending(any(StreamPendingRangeArgs.class)))
				.thenReturn(List.of(new PendingEntry(msgId, "dead-pod-99", 45000L, 2L)));
		when(originStream.claim("order-service-group", "fixed-pod-01", 30000L, TimeUnit.MILLISECONDS, msgId))
				.thenReturn(Map.of(msgId, payload));

		// When
		int count = consumer.reclaimTimedOutPendingMessages();

		// Then
		assertEquals(1, count);
		verify(createOrderUseCase, times(1)).process(any(OrderCreatedOutboundEvent.class));
		verify(originStream, times(1)).ack("order-service-group", msgId);
		verify(dlqStream, never()).add(any());
	}

	/**
	 * <p><b>Feature:</b> BL-03 超過最大重試次數轉發死信佇列（DLQ）並清除原 PEL</p>
	 * <p><b>Scenario:</b> 毒藥訊息 {@code deliveryCount = 4 > maxRetries(3)} 時，不再重試，直接寫入 DLQ 並對原 Stream ACK</p>
	 * <ul>
	 *   <li><b>Given</b> 群組 PEL 存在 1 筆 {@code deliveryCount = 4} 超過 {@code maxRetries = 3} 的逾時訊息</li>
	 *   <li><b>When</b> 呼叫 {@code reclaimTimedOutPendingMessages()}</li>
	 *   <li><b>Then</b> 不再呼叫 {@code CreateOrderUseCase}，改將訊息轉入 {@code stream:dlq:orders} 並執行 {@code XACK}</li>
	 * </ul>
	 */
	@Test
	@SuppressWarnings("unchecked")
	void givenPendingExceedingMaxRetries_whenReclaim_thenMovedToDlqAndAckedWithoutCallingUseCase() {
		// Given
		StreamMessageId poisonId = new StreamMessageId(3000L, 0L);
		when(originStream.listPending(any(StreamPendingRangeArgs.class)))
				.thenReturn(List.of(new PendingEntry(poisonId, "dead-pod-88", 60000L, 4L)));
		when(originStream.range(any(StreamRangeArgs.class)))
				.thenReturn(Map.of(poisonId, Map.of("badField", "CORRUPTED")));
		when(dlqStream.add(any(StreamAddArgs.class))).thenReturn(new StreamMessageId(9999L, 0L));

		// When
		int count = consumer.reclaimTimedOutPendingMessages();

		// Then
		assertEquals(1, count);
		verify(createOrderUseCase, never()).process(any());
		verify(dlqStream, times(1)).add(any(StreamAddArgs.class));
		verify(originStream, times(1)).ack("order-service-group", poisonId);
	}

	/**
	 * <p><b>Feature:</b> BL-01 預設自動 Consumer 命名規則</p>
	 * <p><b>Scenario:</b> 未設定自訂名稱時，依應用名稱與主機名稱產生穩定且合法的識別碼</p>
	 */
	@Test
	void givenBlankConsumerName_whenResolveConsumerName_thenStableAndPrefixedWithAppName() {
		OrderStreamProperties autoProps = new OrderStreamProperties();
		autoProps.setApplicationName("watch-dog-module");
		autoProps.setConsumerName("");

		String first = autoProps.resolveConsumerName();
		String second = autoProps.resolveConsumerName();

		assertEquals(first, second);
		assertTrue(first.startsWith("watch-dog-module-"));
	}

	private Map<Object, Object> validPayloadMap(UUID eventId, String userId, String productId) {
		Map<Object, Object> map = new LinkedHashMap<>();
		map.put("eventId", eventId.toString());
		map.put("eventType", "FlashSaleOrderCreated");
		map.put("tenantId", "TENANT-DEFAULT");
		map.put("occurredAt", Instant.now().toString());
		map.put("userId", userId);
		map.put("productId", productId);
		return map;
	}
}
