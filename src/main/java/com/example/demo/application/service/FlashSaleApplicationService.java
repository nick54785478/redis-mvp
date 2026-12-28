package com.example.demo.application.service;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.example.demo.application.port.in.PurchaseLimitedItemUseCase;
import com.example.demo.application.port.out.CacheStateManagerPort;
import com.example.demo.application.port.out.DistributedLockerPort;
import com.example.demo.application.port.out.StreamEventPublisherPort;
import com.example.demo.application.contract.command.PublishOutboundEventCommand;
import com.example.demo.application.contract.event.OrderCreatedOutboundEvent;
import com.example.demo.infra.annotation.FlashSaleRateLimit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Application Service] 秒殺搶購服務實作</b>
 * <p>
 * 負責協調整個搶購流程：AOP限流防護 -> 分散式鎖防連點 -> 快取庫存原子扣減 -> 發佈非同步落庫事件。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
class FlashSaleApplicationService implements PurchaseLimitedItemUseCase {

	private final DistributedLockerPort distributedLocker;
	private final CacheStateManagerPort cacheStateManager;
	private final StreamEventPublisherPort streamPublisher;

	private static final String STREAM_KEY = "stream:outbound:orders";

	@Override
	@FlashSaleRateLimit(keyString = "'ratelimit:api:purchase:' + #userId") // 1. [API 防護]：宣告式限流
	public String purchase(String userId, String productId) {

		// 防呆/防連點鎖：鎖住該使用者，避免同一個人在 1 秒內發出 100 次請求導致重複購買
		String lockKey = "lock:purchase:" + userId;

		// 嘗試獲取鎖，最多等待 2 秒，獲取後鎖定 5 秒
		return distributedLocker.executeWithLock(lockKey, 2, 5, TimeUnit.SECONDS, () -> {

			String userPurchasedKey = "user:purchased:" + productId + ":" + userId;
			String inventoryKey = "inventory:" + productId;

			// 2. [狀態檢驗]：檢查是否已經買過了 (防重)
			if (cacheStateManager.getValue(userPurchasedKey) != null) {
				return "您已經搶購過此商品，無法重複購買！";
			}

			// 3. [庫存校驗與原子扣減]：純記憶體操作，速度極快，且保證不超賣
			Long currentStock = cacheStateManager.decrement(inventoryKey);
			if (currentStock < 0) {
				// 若扣減後小於 0，代表已經賣完了 (甚至可能被扣到 -1 去了)
				// 註：實務上可以再補一個 increment 加回來，或讓它維持負數也無妨
				return "很抱歉，商品已售完！";
			}

			// 標記該使用者已購買 (設定 24 小時過期，避免長時間佔用記憶體)
			// 這裡不需要再針對庫存 (inventoryKey) 去 setValue，因為 decrement 已經在 Redis 端扣完庫存了
			cacheStateManager.setValue(userPurchasedKey, true, 24, TimeUnit.HOURS);

			// 4. [非同步解耦與持久化起點]：發佈領域事件
			UUID eventId = UUID.randomUUID();
			OrderCreatedOutboundEvent event = new OrderCreatedOutboundEvent(eventId, "FlashSaleOrderCreated",
					"TENANT-DEFAULT", Instant.now(), userId, productId);

			// 包裝成發佈命令，並設置 Stream 的最大長度為 10000 (近似修剪)，避免記憶體溢位
			PublishOutboundEventCommand<OrderCreatedOutboundEvent> command = new PublishOutboundEventCommand<>(
					STREAM_KEY, event, 10000);

			// 推送至基礎設施層 (Redis Stream)
			streamPublisher.publish(command);

			log.info("使用者 [{}] 搶購 [{}] 成功！事件已推入 Stream 準備非同步落庫。", userId, productId);
			return "搶購成功！系統處理中，請稍後至訂單中心查看付款資訊。";
		});
	}
}