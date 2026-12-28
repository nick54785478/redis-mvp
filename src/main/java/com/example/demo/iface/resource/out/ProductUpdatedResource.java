package com.example.demo.iface.resource.out;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * <b>[Presentation Response Resource] 商品靜態資訊更新成功回應載體（Pure Data Carrier）</b>
 *
 * @param productId      商品業務識別碼
 * @param name           更新後商品名稱
 * @param description    更新後商品描述
 * @param price          更新後商品售價
 * @param status         更新後商品狀態
 * @param initialStock   活動初始配置庫存
 * @param availableStock 當前即時剩餘庫存（不受靜態更新影響）
 * @param soldOut        是否已售完
 * @param updatedAt      最後更新時間
 */
public record ProductUpdatedResource(
		String productId,
		String name,
		String description,
		BigDecimal price,
		String status,
		long initialStock,
		long availableStock,
		boolean soldOut,
		Instant updatedAt) {
}
