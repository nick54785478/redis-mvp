package com.example.demo.application.contract.dto;

import java.math.BigDecimal;
import java.time.Instant;

import com.example.demo.domain.product.aggregate.vo.ProductStatus;

/**
 * <b>[Application DTO] 商品查詢結果載體（Pure Data Carrier）</b>
 * <p>
 * 結合「商品靜態詳情」與「Redis 動態即時庫存」之純資料載體，不包含任何轉換邏輯。
 * </p>
 *
 * @param productId      商品業務識別碼
 * @param name           商品名稱
 * @param description    商品描述
 * @param price          商品售價
 * @param status         商品狀態
 * @param initialStock   活動初始配置庫存
 * @param availableStock 當前即時剩餘可搶購庫存（負值已正規化為 0）
 * @param soldOut        是否已售完
 * @param createdAt      建立時間
 * @param updatedAt      最後更新時間
 */
public record ProductGottenResult(
		String productId,
		String name,
		String description,
		BigDecimal price,
		ProductStatus status,
		long initialStock,
		long availableStock,
		boolean soldOut,
		Instant createdAt,
		Instant updatedAt) {
}
