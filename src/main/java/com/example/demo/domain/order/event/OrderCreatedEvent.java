package com.example.demo.domain.order.event;

import java.time.Instant;
import java.util.UUID;

/**
 * <b>[Domain Event] 訂單已建立事件</b>
 * <p>
 * 當 {@code Order} 聚合根由秒殺來源事件建立完成時觸發。
 * </p>
 *
 * @param eventId       領域事件唯一識別碼
 * @param orderId       訂單業務編號
 * @param sourceEventId 觸發建單之來源事件 ID（冪等識別碼）
 * @param userId        購買者使用者 ID
 * @param productId     購買商品業務 ID
 * @param occurredAt    事件發生時間（UTC）
 */
public record OrderCreatedEvent(
		UUID eventId,
		String orderId,
		UUID sourceEventId,
		String userId,
		String productId,
		Instant occurredAt) {
}
