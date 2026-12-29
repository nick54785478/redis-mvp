package com.example.demo.domain.order.event;

import java.time.Instant;
import java.util.UUID;

/**
 * <b>[Domain Event] 訂單已付款事件</b>
 * <p>
 * 當 {@code Order} 聚合根成功由 {@code PENDING_PAYMENT} 轉移至 {@code PAID} 時觸發。
 * </p>
 *
 * @param eventId    領域事件唯一識別碼
 * @param orderId    訂單業務編號
 * @param userId     購買者使用者 ID
 * @param productId  購買商品業務 ID
 * @param occurredAt 付款完成時間（UTC）
 */
public record OrderPaidEvent(
		UUID eventId,
		String orderId,
		String userId,
		String productId,
		Instant occurredAt) {
}
