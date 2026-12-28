package com.example.demo.application.port.in;

import com.example.demo.application.contract.event.OrderCreatedOutboundEvent;

/**
 * <b>[Application Input Port] 建立訂單與持久化使用案例</b>
 */
public interface CreateOrderUseCase {

	/**
	 * 處理秒殺成功後的非同步落庫邏輯
	 * 
	 * @param event 由上游推播過來的訂單已建立事件
	 */
	void process(OrderCreatedOutboundEvent event);
}