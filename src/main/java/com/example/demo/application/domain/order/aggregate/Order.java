package com.example.demo.application.domain.order.aggregate;

import java.time.Instant;
import java.util.UUID;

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
 * <b>[Domain Aggregate Root] 訂單聚合根 (Pragmatic DDD)</b>
 * <p>
 * 允許 JPA 註解進入領域層以減少 Entity 轉換負擔。 透過 private setter 與 protected
 * 建構子保護狀態，狀態流轉只能透過業務方法進行。
 * </p>
 */
@Entity
@Table(name = "flash_sale_orders")
@Getter
@ToString
@NoArgsConstructor(access = AccessLevel.PROTECTED) // 供 JPA / Hibernate 反射使用
public class Order {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id; // 資料庫層級的主鍵 (Surrogate Key)

	@Column(nullable = false, unique = true, length = 32)
	private String orderId; // 業務層級的訂單編號 (Business Key)

	@Column(nullable = false, unique = true, updatable = false)
	private UUID sourceEventId; // 來源事件 ID，用來保證冪等性 (加上 unique 索引做資料庫最終防護)

	@Column(nullable = false, length = 64)
	private String userId;

	@Column(nullable = false, length = 64)
	private String productId;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 32)
	private OrderStatus status;

	@Column(nullable = false, updatable = false)
	private Instant createdAt;

	/**
	 * 訂單狀態列舉 (狀態機)
	 */
	public enum OrderStatus {
		PENDING_PAYMENT, // 待付款
		PAID, // 已付款
		CANCELLED // 已取消
	}

	/**
	 * <b>[Factory Method] 建立一筆新的秒殺訂單</b> 封裝了新建訂單的初始狀態與業務規則。
	 */
	public static Order create(UUID sourceEventId, String userId, String productId) {
		Order order = new Order();
		// 實務上 orderId 可能是透過 Snowflake 演算法生成的獨立序號
		order.orderId = "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
		order.sourceEventId = sourceEventId;
		order.userId = userId;
		order.productId = productId;
		order.status = OrderStatus.PENDING_PAYMENT; // 預設狀態：待付款
		order.createdAt = Instant.now();
		return order;
	}

	/**
	 * <b>[Business Behavior] 將訂單標記為已付款</b>
	 */
	public void markAsPaid() {
		if (this.status != OrderStatus.PENDING_PAYMENT) {
			throw new IllegalStateException("只有待付款的訂單可以進行付款！目前狀態: " + this.status);
		}
		this.status = OrderStatus.PAID;
	}

	/**
	 * <b>[Business Behavior] 取消訂單</b>
	 */
	public void cancel(String reason) {
		if (this.status == OrderStatus.PAID) {
			throw new IllegalStateException("已付款的訂單無法直接取消，需走退款流程！");
		}
		this.status = OrderStatus.CANCELLED;
	}
}