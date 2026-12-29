package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.example.demo.domain.order.aggregate.root.Order;
import com.example.demo.domain.order.aggregate.vo.OrderId;
import com.example.demo.domain.order.aggregate.vo.OrderStatus;
import com.example.demo.domain.order.event.OrderCancelledEvent;
import com.example.demo.domain.order.event.OrderCreatedEvent;
import com.example.demo.domain.order.event.OrderPaidEvent;
import com.example.demo.domain.order.exception.InvalidOrderStateException;

/**
 * <b>[Unit Test] Order 純 Java 領域聚合根狀態機與領域事件測試</b>
 */
class OrderDomainTest {

	/**
	 * <p><b>Feature:</b> 訂單領域聚合根建立與不變量檢核</p>
	 * <p><b>Scenario:</b> 建立合法訂單時應自動產生 ORD- 編號、設為待付款並發布 OrderCreatedEvent</p>
	 * <ul>
	 *   <li><b>Given</b> 合法的來源事件 UUID、使用者 ID 與商品 ID</li>
	 *   <li><b>When</b> 呼叫 {@code Order.create} 建立訂單</li>
	 *   <li><b>Then</b> 狀態應為 {@code PENDING_PAYMENT}、編號以 {@code ORD-} 開頭，並發布 1 筆 {@code OrderCreatedEvent}</li>
	 * </ul>
	 */
	@Test
	void givenValidInputs_whenCreateOrder_thenPendingPaymentWithCreatedEvent() {
		// Given
		UUID sourceEventId = UUID.randomUUID();

		// When
		Order order = Order.create(sourceEventId, "USER-001", "PROD-APPLE-WATCH");

		// Then
		assertNotNull(order.getOrderId());
		assertTrue(order.getOrderId().getValue().startsWith("ORD-"));
		assertEquals(sourceEventId, order.getSourceEventId());
		assertEquals("USER-001", order.getUserId());
		assertEquals("PROD-APPLE-WATCH", order.getProductId());
		assertEquals(OrderStatus.PENDING_PAYMENT, order.getStatus());
		assertNotNull(order.getCreatedAt());

		List<Object> events = order.pullDomainEvents();
		assertEquals(1, events.size());
		assertTrue(events.get(0) instanceof OrderCreatedEvent);
		assertTrue(order.pullDomainEvents().isEmpty(), "拉取後領域事件應清空");
	}

	/**
	 * <p><b>Feature:</b> 訂單付款狀態機與領域事件</p>
	 * <p><b>Scenario:</b> 待付款訂單可標記為已付款並發布 OrderPaidEvent；重複付款應拋出 InvalidOrderStateException</p>
	 * <ul>
	 *   <li><b>Given</b> 一筆處於 {@code PENDING_PAYMENT} 狀態的訂單</li>
	 *   <li><b>When</b> 執行 {@code markAsPaid()}，隨後再嘗試執行第二次 {@code markAsPaid()}</li>
	 *   <li><b>Then</b> 首次成功轉移為 {@code PAID} 並發布 {@code OrderPaidEvent}；二次呼叫拋出 {@code InvalidOrderStateException}</li>
	 * </ul>
	 */
	@Test
	void givenPendingOrder_whenMarkAsPaid_thenPaidWithEventAndSecondAttemptRejected() {
		// Given
		Order order = Order.create(UUID.randomUUID(), "USER-002", "PROD-001");
		order.pullDomainEvents();

		// When
		order.markAsPaid();

		// Then
		assertEquals(OrderStatus.PAID, order.getStatus());
		List<Object> events = order.pullDomainEvents();
		assertEquals(1, events.size());
		assertTrue(events.get(0) instanceof OrderPaidEvent);

		assertThrows(InvalidOrderStateException.class, order::markAsPaid);
		assertThrows(InvalidOrderStateException.class, order::cancel, "已付款訂單不可直接取消");
	}

	/**
	 * <p><b>Feature:</b> 訂單取消狀態機與持久化還原</p>
	 * <p><b>Scenario:</b> 待付款訂單可取消並發布 OrderCancelledEvent；reconstitute 還原不應重複發布建立事件</p>
	 * <ul>
	 *   <li><b>Given</b> 透過 {@code Order.reconstitute} 由持久化資料還原一筆待付款訂單</li>
	 *   <li><b>When</b> 檢查初始事件並呼叫 {@code cancel()}</li>
	 *   <li><b>Then</b> 還原當下無建立事件；取消後狀態變為 {@code CANCELLED} 並發布 {@code OrderCancelledEvent}</li>
	 * </ul>
	 */
	@Test
	void givenReconstitutedPendingOrder_whenCancel_thenCancelledWithEvent() {
		// Given
		Order order = Order.reconstitute(
				OrderId.of("ORD-12345678"),
				UUID.randomUUID(),
				"USER-003",
				"PROD-001",
				OrderStatus.PENDING_PAYMENT,
				Instant.now());
		assertTrue(order.pullDomainEvents().isEmpty(), "reconstitute 不應觸發 OrderCreatedEvent");

		// When
		order.cancel();

		// Then
		assertEquals(OrderStatus.CANCELLED, order.getStatus());
		List<Object> events = order.pullDomainEvents();
		assertEquals(1, events.size());
		assertTrue(events.get(0) instanceof OrderCancelledEvent);
		assertThrows(InvalidOrderStateException.class, order::markAsPaid, "已取消訂單不可付款");
	}

	/**
	 * <p><b>Feature:</b> 訂單輸入不變量檢核</p>
	 * <p><b>Scenario:</b> 傳入 null 或空白必填欄位時應立即拒絕</p>
	 */
	@Test
	void givenInvalidArguments_whenCreateOrderOrOrderId_thenThrowIllegalArgumentException() {
		assertThrows(IllegalArgumentException.class, () -> Order.create(null, "USER-1", "PROD-1"));
		assertThrows(IllegalArgumentException.class, () -> Order.create(UUID.randomUUID(), "  ", "PROD-1"));
		assertThrows(IllegalArgumentException.class, () -> Order.create(UUID.randomUUID(), "USER-1", ""));
		assertThrows(IllegalArgumentException.class, () -> OrderId.of(" "));
	}
}
