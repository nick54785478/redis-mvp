package com.example.demo.infra.persistence.order.entity;

import java.time.Instant;
import java.util.UUID;

import com.example.demo.domain.order.aggregate.vo.OrderStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * <b>[Infrastructure Persistence Entity] 秒殺訂單資料表映射實體</b>
 * <p>
 * 對應資料表 {@code flash_sale_orders}，僅供基礎設施層 JPA / Hibernate 進行持久化讀寫，
 * 徹底隔離領域層 {@code Order} 聚合根與 ORM 技術細節。
 * </p>
 */
@Entity
@Table(name = "flash_sale_orders")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OrderEntity {

	/** 資料庫層級自動遞增主鍵（Surrogate Key） */
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	/** 業務層級訂單編號（Business Key，具備唯一約束） */
	@Column(name = "order_id", nullable = false, unique = true, length = 32)
	private String orderId;

	/** 來源事件唯一識別碼（加上 unique 索引作為消費冪等最終防線） */
	@Column(name = "source_event_id", nullable = false, unique = true, updatable = false)
	private UUID sourceEventId;

	/** 購買者使用者 ID */
	@Column(name = "user_id", nullable = false, length = 64)
	private String userId;

	/** 購買商品業務 ID */
	@Column(name = "product_id", nullable = false, length = 64)
	private String productId;

	/** 訂單狀態 */
	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 32)
	private OrderStatus status;

	/** 訂單建立時間（UTC） */
	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	/**
	 * 建立新訂單持久化實體（供 {@code OrderRepositoryAdapter} 映射使用）
	 *
	 * @param orderId       業務訂單編號
	 * @param sourceEventId 來源事件 UUID
	 * @param userId        購買者使用者 ID
	 * @param productId     購買商品業務 ID
	 * @param status        訂單狀態
	 * @param createdAt     建立時間
	 */
	public OrderEntity(
			String orderId,
			UUID sourceEventId,
			String userId,
			String productId,
			OrderStatus status,
			Instant createdAt) {
		this.orderId = orderId;
		this.sourceEventId = sourceEventId;
		this.userId = userId;
		this.productId = productId;
		this.status = status;
		this.createdAt = createdAt;
	}
}
