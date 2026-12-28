package com.example.demo.iface.resource.out;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * <b>[Presentation Response Resource] 商品建立成功回應載體（Pure Data Carrier）</b>
 *
 * @param productId      商品業務識別碼
 * @param name           商品名稱
 * @param description    商品描述
 * @param price          商品售價
 * @param status         商品狀態
 * @param initialStock   活動初始配置庫存
 * @param availableStock 預熱後即時庫存
 * @param soldOut        是否已售完
 * @param createdAt      建立時間
 */
public record ProductCreatedResource(
		String productId,
		String name,
		String description,
		BigDecimal price,
		String status,
		long initialStock,
		long availableStock,
		boolean soldOut,
		Instant createdAt) {
}
