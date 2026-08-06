package com.example.demo.application.shared.exception;

/**
 * <b>[Exception] 限流觸發例外</b> 當系統資源達到設定的閾值，拒絕服務時拋出。
 */
public class RateLimitExceededException extends RuntimeException {
	/**
	 * 
	 */
	private static final long serialVersionUID = -7403136737045881110L;

	public RateLimitExceededException(String message) {
		super(message);
	}
}