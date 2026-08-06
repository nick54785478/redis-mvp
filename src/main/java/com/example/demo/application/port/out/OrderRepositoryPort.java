package com.example.demo.application.port.out;

import java.util.UUID;

import com.example.demo.application.domain.order.aggregate.Order;

/**
 * <b>[Application Outbound Port] 訂單儲存庫接口</b>
 * <p>
 * 供 Application Service 呼叫，定義了對訂單 Aggregate 的持久化操作。
 * </p>
 */
public interface OrderRepositoryPort {

	/**
	 * 儲存訂單聚合根
	 * 
	 * @param order 欲儲存的訂單
	 */
	void save(Order order);

	/**
	 * 檢查指定的來源事件 ID 是否已經處理過 (用於冪等性防禦)
	 * 
	 * @param sourceEventId 事件 ID
	 * @return 若資料庫中已存在該事件建立的訂單，回傳 true
	 */
	boolean existsBySourceEventId(UUID sourceEventId);
}