package com.example.demo.application.port.in;

import com.example.demo.application.contract.command.WarmupProductStockCommand;
import com.example.demo.application.contract.dto.ProductStockGottenResult;

/**
 * <b>[Application Inbound Port] 顯式預熱／重置商品即時庫存使用案例</b>
 * <p>
 * 供營運於活動開始前或補貨時，顯式將目標庫存寫入 Redis 原子計數器（{@code inventory:{productId}}）。
 * </p>
 */
public interface WarmupProductStockUseCase {

	/**
	 * 預熱或重置指定商品的 Redis 即時庫存
	 *
	 * @param command 預熱庫存命令
	 * @return 預熱後的即時庫存狀態
	 */
	ProductStockGottenResult warmup(WarmupProductStockCommand command);
}
