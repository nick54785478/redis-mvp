package com.example.demo.domain.product.event;

import java.time.Instant;
import java.util.UUID;

/**
 * <b>[Domain Event] 商品活動庫存已預熱事件</b>
 * <p>
 * 當營運顯式調整或重新預熱商品初始庫存配額時觸發。
 * </p>
 *
 * @param eventId       領域事件唯一識別碼
 * @param productId     商品業務識別碼
 * @param warmedUpStock 預熱目標庫存數量
 * @param occurredAt    事件發生時間
 */
public record ProductStockWarmedUpEvent(
		UUID eventId,
		String productId,
		long warmedUpStock,
		Instant occurredAt) {
}
