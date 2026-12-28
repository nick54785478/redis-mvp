package com.example.demo.domain.product.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import com.example.demo.domain.product.aggregate.vo.ProductStatus;

/**
 * <b>[Domain Event] 商品靜態資訊已更新事件</b>
 * <p>
 * 當商品靜態屬性（名稱、描述、售價、狀態）異動時觸發，不包含即時庫存變更。
 * </p>
 *
 * @param eventId    領域事件唯一識別碼
 * @param productId  商品業務識別碼
 * @param name       更新後商品名稱
 * @param price      更新後商品售價
 * @param status     更新後商品狀態
 * @param occurredAt 事件發生時間
 */
public record ProductUpdatedEvent(
		UUID eventId,
		String productId,
		String name,
		BigDecimal price,
		ProductStatus status,
		Instant occurredAt) {
}
