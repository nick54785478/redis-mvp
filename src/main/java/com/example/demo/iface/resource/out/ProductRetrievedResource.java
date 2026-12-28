package com.example.demo.iface.resource.out;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * <b>[Presentation Response Resource] 商品詳情查詢回應載體（Pure Data Carrier）</b>
 * <p>
 * 呈現動靜組裝後的商品靜態主檔與即時剩餘庫存資訊。
 * </p>
 *
 * @param productId      商品業務識別碼
 * @param name           商品名稱
 * @param description    商品描述
 * @param price          商品售價
 * @param status         商品狀態
 * @param initialStock   活動初始配置庫存
 * @param availableStock 當前即時剩餘庫存
 * @param soldOut        是否已售完
 * @param createdAt      建立時間
 * @param updatedAt      最後更新時間
 */
public record ProductRetrievedResource(
		String productId,
		String name,
		String description,
		BigDecimal price,
		String status,
		long initialStock,
		long availableStock,
		boolean soldOut,
		Instant createdAt,
		Instant updatedAt) {
}
