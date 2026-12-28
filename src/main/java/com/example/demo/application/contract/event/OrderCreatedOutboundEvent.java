package com.example.demo.application.contract.event;

import java.time.Instant;
import java.util.UUID;

/**
 * <b>[Outbound Event] 秒殺訂單已建立事件</b>
 * <p>
 * 當使用者在秒殺系統中成功扣減快取庫存時發出。 此事件將透過 Redis Stream 傳遞，供下游「訂單微服務」進行資料庫非同步落庫 (Persist
 * to DB)， 以及「通知微服務」發送推播或簡訊。
 * </p>
 */
public record OrderCreatedOutboundEvent(
		// ==========================================
		// 實作 OutboundEvent 契約的共用元數據 (Metadata)
		// ==========================================

		/**
		 * 宇宙唯一事件識別碼 (供下游 Consumer 進行 Idempotent 去重，防止重複建單)
		 */
		UUID eventId,

		/**
		 * 事件類型 (例如 "FlashSaleOrderCreated"，供下游反序列化或路由使用)
		 */
		String eventType,

		/**
		 * 租戶 ID
		 */
		String tenantId,

		/**
		 * 系統正式發出此事件的時間戳記
		 */
		Instant occurredAt,

		// ==========================================
		// 本事件專屬的業務資料 (Payload)
		// ==========================================

		/**
		 * 搶購成功的會員 ID
		 */
		String userId,

		/**
		 * 搶購的商品 ID
		 */
		String productId

) implements OutboundEvent {
}