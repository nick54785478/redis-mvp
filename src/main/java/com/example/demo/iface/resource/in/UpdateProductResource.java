package com.example.demo.iface.resource.in;

import java.math.BigDecimal;

import com.example.demo.domain.product.aggregate.vo.ProductStatus;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * <b>[Presentation Request Resource] 更新商品靜態資訊請求載體（Pure Data Carrier）</b>
 *
 * @param name        新商品名稱
 * @param description 新商品描述
 * @param price       新商品售價
 * @param status      新商品狀態
 */
public record UpdateProductResource(
		@NotBlank(message = "商品名稱不能為空")
		@Size(max = 128, message = "商品名稱長度不能超過 128 字元")
		String name,

		@Size(max = 1024, message = "商品描述長度不能超過 1024 字元")
		String description,

		@NotNull(message = "商品售價不能為空")
		@DecimalMin(value = "0.00", message = "商品售價不能小於 0")
		BigDecimal price,

		@NotNull(message = "商品狀態不能為空")
		ProductStatus status) {
}
