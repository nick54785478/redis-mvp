package com.example.demo.iface.resource.out;

/**
 * <b>[Presentation Response Resource] 商品動態即時庫存回應載體（Pure Data Carrier）</b>
 *
 * @param productId      商品業務識別碼
 * @param availableStock 當前即時剩餘庫存
 * @param soldOut        是否已售完
 */
public record ProductStockRetrievedResource(
		String productId,
		long availableStock,
		boolean soldOut) {
}
