package com.example.demo.iface.resource.in;

import jakarta.validation.constraints.Min;

/**
 * <b>[Presentation Request Resource] 預熱／重置商品庫存請求載體（Pure Data Carrier）</b>
 *
 * @param stock 目標預熱庫存（選填；若為 {@code null} 則沿用商品既有的初始配置庫存）
 */
public record WarmupProductStockResource(
		@Min(value = 0, message = "預熱庫存不能小於 0")
		Long stock) {
}
