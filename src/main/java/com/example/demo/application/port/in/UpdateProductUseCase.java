package com.example.demo.application.port.in;

import com.example.demo.application.contract.command.UpdateProductCommand;
import com.example.demo.application.contract.dto.ProductGottenResult;

/**
 * <b>[Application Inbound Port] 更新商品靜態資訊使用案例</b>
 * <p>
 * 嚴格遵守動靜分離與旁路緩存原則：僅更新資料庫中的商品靜態主檔，於交易提交後刪除靜態快取，絕不覆寫即時庫存。
 * </p>
 */
public interface UpdateProductUseCase {

	/**
	 * 更新指定商品的靜態資訊
	 *
	 * @param command 更新商品命令
	 * @return 更新後的商品資訊（結合當前即時庫存）
	 */
	ProductGottenResult update(UpdateProductCommand command);
}
