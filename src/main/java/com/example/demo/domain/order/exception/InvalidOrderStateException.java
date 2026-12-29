package com.example.demo.domain.order.exception;

/**
 * <b>[Domain Exception] 訂單狀態流轉非法例外</b>
 * <p>
 * 當試圖執行違反訂單狀態機規則的操作（例如重複付款、直接取消已付款訂單）時拋出。
 * 繼承 {@link IllegalStateException} 以維持與既有表現層 400 Bad Request 處理邏輯相容。
 * </p>
 */
public class InvalidOrderStateException extends IllegalStateException {

	private static final long serialVersionUID = 1L;

	/**
	 * 建立訂單狀態非法領域例外
	 *
	 * @param message 具體違反之狀態機規則說明
	 */
	public InvalidOrderStateException(String message) {
		super(message);
	}
}
