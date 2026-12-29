package com.example.demo.domain.order.exception;

/**
 * <b>[Domain Exception] 查無訂單例外</b>
 * <p>
 * 當依據訂單業務編號查詢或操作不存在的訂單時拋出。
 * </p>
 */
public class OrderNotFoundException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final String orderId;

	/**
	 * 建立查無訂單領域例外
	 *
	 * @param orderId 查無資料的訂單業務編號
	 */
	public OrderNotFoundException(String orderId) {
		super("找不到指定的訂單: " + orderId);
		this.orderId = orderId;
	}

	/**
	 * 取得查無資料的訂單業務編號
	 *
	 * @return 訂單業務編號
	 */
	public String getOrderId() {
		return orderId;
	}
}
