package com.example.demo.domain.order.aggregate.root;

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
import lombok.ToString;

/**
 * <b>[Domain Aggregate Root] 訂單聚合根（Pragmatic DDD）</b>
 * <p>
 * 代表秒殺搶購成功後透過 Redis Stream 非同步落庫的訂單實體。
 * 本類別採務實型 DDD（Pragmatic DDD）實作，允許 JPA 註解進入領域層以減少 Entity 映射成本；
 * 同時不開放外部 Setter 並限制無參建構子為 {@code protected}，確保訂單狀態機流轉（待付款 → 已付款 / 已取消）
 * 只能透過明確的領域行為方法進行。
 * </p>
 */
@Entity
@Table(name = "flash_sale_orders")
@Getter
@ToString
@NoArgsConstructor(access = AccessLevel.PROTECTED) // 供 JPA / Hibernate 反射實例化使用，禁止外部直接 new
public class Order {

	/** 資料庫自動遞增代理主鍵（Surrogate Key） */
	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	/** 業務層級訂單編號（Business Key，例如 {@code ORD-A1B2C3D4}，具備唯一約束） */
	@Column(nullable = false, unique = true, length = 32)
	private String orderId;

	/** 來源事件唯一識別碼（加上 unique 索引，作為分散式消費 At-Least-Once 冪等性的資料庫最終防線） */
	@Column(nullable = false, unique = true, updatable = false)
	private UUID sourceEventId;

	/** 搶購成功的使用者識別碼 */
	@Column(nullable = false, length = 64)
	private String userId;

	/** 搶購的商品業務識別碼 */
	@Column(nullable = false, length = 64)
	private String productId;

	/** 訂單當前狀態（狀態機：{@link OrderStatus#PENDING_PAYMENT} / {@link OrderStatus#PAID} / {@link OrderStatus#CANCELLED}） */
	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 32)
	private OrderStatus status;

	/** 訂單建立時間（UTC，建立後不可變更） */
	@Column(nullable = false, updatable = false)
	private Instant createdAt;

	/**
	 * <b>[Factory Method] 建立一筆新的秒殺訂單</b>
	 * <p>
	 * 封裝新建訂單的初始狀態與業務規則：自動產生業務單號並預設為 {@link OrderStatus#PENDING_PAYMENT}（待付款）。
	 * </p>
	 *
	 * @param sourceEventId 觸發建單的 Redis Stream 來源事件 ID（用於保證消費冪等性）
	 * @param userId        購買者使用者 ID
	 * @param productId     購買之商品業務 ID
	 * @return 處於待付款狀態的新建 {@link Order} 聚合根
	 */
	public static Order create(UUID sourceEventId, String userId, String productId) {
		Order order = new Order();
		// 實務上 orderId 可改由 Snowflake 等分散式序號演算法產生，避免碰撞並維持時間有序性
		order.orderId = "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
		order.sourceEventId = sourceEventId;
		order.userId = userId;
		order.productId = productId;
		order.status = OrderStatus.PENDING_PAYMENT;
		order.createdAt = Instant.now();
		return order;
	}

	/**
	 * <b>[Business Behavior] 將訂單標記為已付款</b>
	 * <p>
	 * 狀態機防禦：僅允許由 {@link OrderStatus#PENDING_PAYMENT} 轉移至 {@link OrderStatus#PAID}。
	 * </p>
	 *
	 * @throws IllegalStateException 當訂單目前狀態非待付款時拋出
	 */
	public void markAsPaid() {
		if (this.status != OrderStatus.PENDING_PAYMENT) {
			throw new IllegalStateException("只有待付款的訂單可以進行付款！目前狀態: " + this.status);
		}
		this.status = OrderStatus.PAID;
	}

	/**
	 * <b>[Business Behavior] 取消訂單</b>
	 * <p>
	 * 狀態機防禦：已付款（{@link OrderStatus#PAID}）的訂單不可直接取消，須改走退款流程。
	 * </p>
	 *
	 * @throws IllegalStateException 當訂單已完成付款時拋出
	 */
	public void cancel() {
		if (this.status == OrderStatus.PAID) {
			throw new IllegalStateException("已付款的訂單無法直接取消，需走退款流程！");
		}
		this.status = OrderStatus.CANCELLED;
	}
}