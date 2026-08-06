package com.example.demo.application.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.domain.order.aggregate.Order;
import com.example.demo.application.port.in.CreateOrderUseCase;
import com.example.demo.application.port.out.OrderRepositoryPort;
import com.example.demo.application.shared.event.OrderCreatedOutboundEvent;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Application Service] 非同步建立訂單服務實作</b>
 * <p>
 * 負責接收 Redis Stream 消費者傳來的事件，將其轉化為 Order Aggregate 領域物件， 並進行安全的關聯式資料庫落庫操作。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
class OrderApplicationService implements CreateOrderUseCase {

	private final OrderRepositoryPort orderRepository;

	/**
	 * 處理秒殺成功後的非同步落庫邏輯
	 * <p>
	 * 標註 @Transactional 確保資料庫寫入發生異常時拋出， 外層 Consumer 捕捉到異常後將「不會」發送 Redis
	 * ACK，以便後續觸發重試機制。
	 * </p>
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public void process(OrderCreatedOutboundEvent event) {

		// 1. 【冪等性防禦 (Idempotency)】：
		// 在分散式訊息系統 (如 Redis Stream, Kafka) 中，At-Least-Once 傳遞機制可能會導致同一個事件被重複投遞。
		// 我們利用 eventId 進行防重檢驗，確保同一筆搶購不會產生兩張訂單。
		if (orderRepository.existsBySourceEventId(event.eventId())) {
			// 發生重複事件時不拋出 Exception，而是幽靈處理 (Phantom Processing) 直接 return。
			// 這樣外層 Consumer 才能順利發出 ACK，把這筆幽靈訊息從 Pending 佇列中消除。
			log.warn("攔截到重複的建單事件，EventID: [{}]。直接視為成功，準備發出 ACK。", event.eventId());
			return;
		}

		// 2. 【建立領域聚合根 (Aggregate Root)】：
		// 將事件 (貧血模型) 中的資料，轉換為具有業務規則與狀態的 Order 物件
		Order newOrder = Order.create(event.eventId(), event.userId(), event.productId());

		// 3. 【持久化落庫】：
		// 透過 Output Port 寫入底層資料庫。這裡完全不依賴 JPA 或 MyBatis 等具體實作。
		orderRepository.save(newOrder);

		log.info("秒殺訂單安全落庫成功！Order ID: [{}], User: [{}], Product: [{}]", newOrder.getOrderId(), newOrder.getUserId(),
				newOrder.getProductId());
	}
}