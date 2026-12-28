package com.example.demo.application.contract.command;

import java.math.BigDecimal;

/**
 * <b>[Application Command] 建立商品命令物件</b>
 * <p>
 * 封裝建立新商品與預熱初始庫存所需的輸入參數。
 * </p>
 *
 * @param productId    商品業務識別碼
 * @param name         商品名稱
 * @param description  商品描述
 * @param price        商品售價
 * @param initialStock 活動初始配置庫存
 */
public record CreateProductCommand(
		String productId,
		String name,
		String description,
		BigDecimal price,
		long initialStock) {
}
