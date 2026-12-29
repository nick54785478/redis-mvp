package com.example.demo.iface.exception;

import java.time.Instant;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.example.demo.application.exception.RateLimitExceededException;
import com.example.demo.domain.order.exception.OrderNotFoundException;
import com.example.demo.domain.product.exception.ProductAlreadyExistsException;
import com.example.demo.domain.product.exception.ProductNotFoundException;
import com.fasterxml.jackson.annotation.JsonFormat;

import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Web Adapter] 全域例外攔截與處理器</b>
 * <p>
 * 將後端各層次拋出的 Exception 轉換為標準的 HTTP 狀態碼與 JSON 回應。
 * </p>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

	/**
	 * 1. 處理限流例外 (HTTP 429 Too Many Requests)
	 */
	@ExceptionHandler(RateLimitExceededException.class)
	public ResponseEntity<ErrorResponse> handleRateLimitException(RateLimitExceededException ex) {
		// 限流通常是正常防禦，印 WARN 層級即可，避免 Log 爆量
		log.warn("流量管制攔截: {}", ex.getMessage());

		ErrorResponse response = ErrorResponse.of(HttpStatus.TOO_MANY_REQUESTS.value(), "Too Many Requests",
				ex.getMessage());
		return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
	}

	/**
	 * 2. 處理資源不存在例外 (HTTP 404 Not Found)
	 */
	@ExceptionHandler({ ProductNotFoundException.class, OrderNotFoundException.class })
	public ResponseEntity<ErrorResponse> handleResourceNotFoundException(RuntimeException ex) {
		log.warn("查無領域資源: {}", ex.getMessage());

		ErrorResponse response = ErrorResponse.of(HttpStatus.NOT_FOUND.value(), "Not Found", ex.getMessage());
		return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
	}

	/**
	 * 3. 處理資源重複衝突例外 (HTTP 409 Conflict)
	 */
	@ExceptionHandler(ProductAlreadyExistsException.class)
	public ResponseEntity<ErrorResponse> handleProductAlreadyExistsException(ProductAlreadyExistsException ex) {
		log.warn("商品資源衝突: {}", ex.getMessage());

		ErrorResponse response = ErrorResponse.of(HttpStatus.CONFLICT.value(), "Conflict", ex.getMessage());
		return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
	}

	/**
	 * 4. 處理業務領域邏輯錯誤 (HTTP 400 Bad Request) 例如我們在 Order Aggregate 裡拋出的
	 * IllegalStateException ("只有待付款的訂單可以進行付款！")
	 */
	@ExceptionHandler({ IllegalStateException.class, IllegalArgumentException.class })
	public ResponseEntity<ErrorResponse> handleBusinessRuleException(RuntimeException ex) {
		log.warn("業務邏輯檢核未通過: {}", ex.getMessage());

		ErrorResponse response = ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "Bad Request", ex.getMessage());
		return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
	}

	/**
	 * 3. 處理 DTO 參數驗證錯誤 (HTTP 400 Bad Request) 攔截 @Validated / @Valid 驗證失敗時拋出的例外
	 */
	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<ErrorResponse> handleValidationException(MethodArgumentNotValidException ex) {
		// 將多個欄位驗證錯誤串接成單一訊息
		String errorMessage = ex.getBindingResult().getFieldErrors().stream()
				.map(error -> error.getField() + ": " + error.getDefaultMessage()).collect(Collectors.joining("; "));

		log.warn("參數驗證失敗: {}", errorMessage);

		ErrorResponse response = ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "Validation Failed", errorMessage);
		return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
	}

	/**
	 * 4. 處理系統未預期的例外 (HTTP 500 Internal Server Error) 這是最後一道防線，捕捉所有未特別定義的 Exception
	 */
	@ExceptionHandler(Exception.class)
	public ResponseEntity<ErrorResponse> handleAllUncaughtException(Exception ex) {
		// 未知錯誤必須印出完整的 StackTrace (ERROR 層級) 方便開發者除錯
		log.error("系統發生未預期例外", ex);

		// 為了資訊安全，不要把資料庫報錯或 NullPointer 的詳細堆疊直接丟給前端
		ErrorResponse response = ErrorResponse.of(HttpStatus.INTERNAL_SERVER_ERROR.value(), "Internal Server Error",
				"系統繁忙中，請稍後再試。" // 友善的罐頭訊息
		);
		return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
	}

	/**
	 * <b>[Web DTO] 統一錯誤回應格式</b>
	 */
	public record ErrorResponse(int status, // HTTP 狀態碼 (如 400, 429, 500)
			String error, // 錯誤類型簡稱
			String message, // 給前端顯示的易讀訊息

			@JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSZ", timezone = "UTC") Instant timestamp // 發生時間
	) {
		public static ErrorResponse of(int status, String error, String message) {
			return new ErrorResponse(status, error, message, Instant.now());
		}
	}
}