package com.example.demo.domain.product.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * <b>[Domain Event] 商品已建立事件</b>
 * <p>
 * 當新的 {@code Product} Aggregate Root 建立完成時觸發，記錄建立當下的核心資訊與初始活動配額。
 * </p>
 *
 * @param eventId      領域事件唯一識別碼
 * @param productId    商品業務識別碼
 * @param name         商品名稱
 * @param price        商品售價
 * @param initialStock 活動初始配置庫存
 * @param occurredAt   事件發生時間
 */
public record ProductCreatedEvent(
		UUID eventId,
		String productId,
		String name,
		BigDecimal price,
		long initialStock,
		Instant occurredAt) {
}
