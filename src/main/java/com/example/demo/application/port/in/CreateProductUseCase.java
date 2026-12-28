package com.example.demo.application.port.in;

import com.example.demo.application.contract.command.CreateProductCommand;
import com.example.demo.application.contract.dto.ProductGottenResult;

/**
 * <b>[Application Inbound Port] 建立商品使用案例</b>
 * <p>
 * 負責建立商品靜態主檔、清除可能殘留的防穿透空值快取，並自動將初始配額預熱至 Redis 即時庫存。
 * </p>
 */
public interface CreateProductUseCase {

	/**
	 * 建立新商品並自動預熱 Redis 庫存
	 *
	 * @param command 建立商品命令
	 * @return 新建完成的商品資訊（含預熱後的即時庫存）
	 */
	ProductGottenResult create(CreateProductCommand command);
}
