package com.example.demo.application.contract.dto;

/**
 * <b>[Application DTO] 商品即時庫存查詢結果載體（Pure Data Carrier）</b>
 * <p>
 * 動靜分離之動態庫存回應模型，不包含靜態商品文案，亦不包含轉換邏輯。
 * </p>
 *
 * @param productId      商品業務識別碼
 * @param availableStock 當前即時剩餘可搶購庫存（負值已正規化為 0）
 * @param soldOut        是否已售完
 */
public record ProductStockGottenResult(
		String productId,
		long availableStock,
		boolean soldOut) {
}
