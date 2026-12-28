package com.example.demo.application.contract.command;

/**
 * <b>[Application Command] 顯式預熱或重置商品庫存命令物件</b>
 * <p>
 * 供營運在活動開跑前預熱或補貨重置 Redis 即時庫存。若 {@code stock} 為 {@code null}，則依資料庫既有之初始庫存進行預熱。
 * </p>
 *
 * @param productId 商品業務識別碼
 * @param stock     目標預熱庫存數量（選填；若提供則同步更新商品初始配置庫存）
 */
public record WarmupProductStockCommand(
		String productId,
		Long stock) {
}
