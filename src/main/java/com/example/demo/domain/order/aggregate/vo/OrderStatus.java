package com.example.demo.domain.order.aggregate.vo;


/**
 * 訂單狀態列舉 (狀態機)
 */
public enum OrderStatus {
    PENDING_PAYMENT, // 待付款
    PAID, // 已付款
    CANCELLED // 已取消
}