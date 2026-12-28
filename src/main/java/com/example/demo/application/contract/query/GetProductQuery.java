package com.example.demo.application.contract.query;

/**
 * <b>[Application Query] 查詢商品詳情（動靜組裝）查詢物件</b>
 *
 * @param productId 商品業務識別碼
 */
public record GetProductQuery(String productId) {
}
