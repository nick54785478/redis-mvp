package com.example.demo.iface.resource.in;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * <b>[Presentation Request Resource] 建立商品請求載體（Pure Data Carrier）</b>
 *
 * @param productId    商品業務識別碼
 * @param name         商品名稱
 * @param description  商品描述
 * @param price        商品售價
 * @param initialStock 活動初始配置庫存
 */
public record CreateProductResource(
		@NotBlank(message = "商品 ID 不能為空")
		@Size(max = 64, message = "商品 ID 長度不能超過 64 字元")
		String productId,

		@NotBlank(message = "商品名稱不能為空")
		@Size(max = 128, message = "商品名稱長度不能超過 128 字元")
		String name,

		@Size(max = 1024, message = "商品描述長度不能超過 1024 字元")
		String description,

		@NotNull(message = "商品售價不能為空")
		@DecimalMin(value = "0.00", message = "商品售價不能小於 0")
		BigDecimal price,

		@NotNull(message = "初始庫存不能為空")
		@Min(value = 0, message = "初始庫存不能小於 0")
		Long initialStock) {
}
