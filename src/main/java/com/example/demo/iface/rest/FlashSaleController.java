package com.example.demo.iface.rest;

import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.application.port.in.PurchaseLimitedItemUseCase;
import com.example.demo.iface.dto.PurchaseRequest;
import com.example.demo.iface.dto.PurchaseResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Driving Adapter] 秒殺搶購 Web 控制器</b>
 * <p>
 * 負責接收前端的 HTTP 請求，並觸發應用層的使用案例 (Use Case)。
 * </p>
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/v1/flash-sales")
@RequiredArgsConstructor
public class FlashSaleController {

	// 依賴反轉：只依賴 Port (介面)，不依賴具體的 Application Service
	private final PurchaseLimitedItemUseCase purchaseUseCase;

	/**
	 * 發起搶購請求
	 */
	@PostMapping("/purchase")
	public ResponseEntity<PurchaseResponse> purchase(@Validated @RequestBody PurchaseRequest request) {

		log.info("收到搶購請求 - User: [{}], Product: [{}]", request.userId(), request.productId());

		// 呼叫應用層核心邏輯
		String resultMessage = purchaseUseCase.purchase(request.userId(), request.productId());

		// 將結果包裝回 HTTP 格式
		PurchaseResponse response = new PurchaseResponse(resultMessage);

		// 實務上這裡可以根據 resultMessage 判斷要回傳 200 OK 還是 429 Too Many Requests 等，
		// 但為了 MVP 簡單化，我們統一回傳 200，讓前端依據 message 顯示提示即可。
		return ResponseEntity.ok(response);
	}
}