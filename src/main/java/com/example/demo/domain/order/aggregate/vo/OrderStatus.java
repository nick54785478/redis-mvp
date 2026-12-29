package com.example.demo.domain.order.aggregate.vo;

/**
 * <b>[Value Object] 訂單狀態列舉（狀態機）</b>
 * <p>
 * 定義秒殺訂單於生命週期中的所有合法狀態，狀態流轉由 {@code Order} 聚合根行為方法嚴格把關。
 * </p>
 */
public enum OrderStatus {

	/** 待付款（新建訂單預設狀態） */
	PENDING_PAYMENT,

	/** 已付款（終態之一，不可直接取消） */
	PAID,

	/** 已取消 */
	CANCELLED
}
