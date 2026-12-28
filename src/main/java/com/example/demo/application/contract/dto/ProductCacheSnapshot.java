package com.example.demo.application.contract.dto;

import java.io.Serial;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * <b>[Application DTO] 商品靜態快取快照與空值哨兵（Pure Data Carrier）</b>
 * <p>
 * 專供旁路緩存（{@code cache:product:detail:{productId}}）序列化儲存使用。
 * 嚴格遵守動靜分離，不含即時剩餘庫存；並透過 {@code missing} 欄位區分「有效商品」與「防穿透空值哨兵」。
 * </p>
 *
 * @param missing      {@code true} 代表防快取穿透空值哨兵；{@code false} 代表有效靜態商品快照
 * @param productId    商品業務識別碼
 * @param name         商品名稱
 * @param description  商品描述
 * @param price        商品售價
 * @param status       商品狀態名稱
 * @param initialStock 活動初始配置庫存
 * @param createdAt    建立時間
 * @param updatedAt    最後更新時間
 */
public record ProductCacheSnapshot(
		boolean missing,
		String productId,
		String name,
		String description,
		BigDecimal price,
		String status,
		long initialStock,
		Instant createdAt,
		Instant updatedAt) implements Serializable {

	@Serial
	private static final long serialVersionUID = 1L;
}
