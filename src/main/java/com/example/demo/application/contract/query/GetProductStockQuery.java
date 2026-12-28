package com.example.demo.application.contract.query;

/**
 * <b>[Application Query] 查詢商品動態即時庫存查詢物件</b>
 *
 * @param productId 商品業務識別碼
 */
public record GetProductStockQuery(String productId) {
}
