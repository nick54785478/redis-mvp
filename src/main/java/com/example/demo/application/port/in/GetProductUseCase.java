package com.example.demo.application.port.in;

import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.query.GetProductQuery;

/**
 * <b>[Application Inbound Port] 查詢商品詳情（動靜組裝）使用案例</b>
 * <p>
 * 結合「旁路緩存（含防擊穿雙重檢查鎖、防穿透空值哨兵與防雪崩隨機 TTL）」與「Redis 動態即時庫存」組裝回傳。
 * </p>
 */
public interface GetProductUseCase {

	/**
	 * 依據商品業務識別碼查詢商品詳情與即時庫存
	 *
	 * @param query 查詢商品命令物件
	 * @return 組裝完成的商品詳情與即時庫存結果
	 */
	ProductGottenResult getProduct(GetProductQuery query);
}
