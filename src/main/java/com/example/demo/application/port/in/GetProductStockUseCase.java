package com.example.demo.application.port.in;

import com.example.demo.application.contract.dto.ProductStockGottenResult;
import com.example.demo.application.contract.query.GetProductStockQuery;

/**
 * <b>[Application Inbound Port] 查詢商品動態即時庫存使用案例</b>
 * <p>
 * 動靜分離之純動態端點合約，供前端高頻獨立輪詢商品剩餘庫存與售完狀態。
 * </p>
 */
public interface GetProductStockUseCase {

	/**
	 * 查詢指定商品的當前即時剩餘庫存
	 *
	 * @param query 查詢商品即時庫存物件
	 * @return 即時庫存結果
	 */
	ProductStockGottenResult getProductStock(GetProductStockQuery query);
}
