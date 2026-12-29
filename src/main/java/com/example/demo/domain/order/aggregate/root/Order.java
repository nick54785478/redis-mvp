package com.example.demo.domain.order.aggregate.root;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.example.demo.domain.order.aggregate.vo.OrderId;
import com.example.demo.domain.order.aggregate.vo.OrderStatus;
import com.example.demo.domain.order.event.OrderCancelledEvent;
import com.example.demo.domain.order.event.OrderCreatedEvent;
import com.example.demo.domain.order.event.OrderPaidEvent;
import com.example.demo.domain.order.exception.InvalidOrderStateException;

/**
 * <b>[Domain Aggregate Root] 訂單聚合根（Pure Java DDD）</b>
 * <p>
 * 屬於領域層核心模型，嚴格遵守純 Java（Pure Java）規範，不依賴 Spring、JPA、Lombok 或任何外部基礎設施套件。
 * 封裝秒殺訂單的建立不變量、狀態機流轉規則（{@link OrderStatus#PENDING_PAYMENT} → {@link OrderStatus#PAID} / {@link OrderStatus#CANCELLED}）
 * 以及領域事件發佈機制；持久化映射由基礎設施層的 {@code OrderEntity} 與 {@code OrderRepositoryAdapter} 獨立承擔。
 * </p>
 */
public class Order {

	/** 業務層級訂單編號（Aggregate Identity，不可變更） */
	private final OrderId orderId;

	/** 觸發建單之來源事件唯一識別碼（消費冪等識別鍵，不可變更） */
	private final UUID sourceEventId;

	/** 搶購成功的使用者識別碼 */
	private final String userId;

	/** 搶購的商品業務識別碼 */
	private final String productId;

	/** 訂單當前狀態（僅能透過領域行為方法異動） */
	private OrderStatus status;

	/** 訂單建立時間（UTC，建立後不可變更） */
	private final Instant createdAt;

	/** 暫存尚未對外發佈的領域事件佇列 */
	private final List<Object> domainEvents = new ArrayList<>();

	/**
	 * 私有全參數建構子，強制外部透過 {@link #create} 或 {@link #reconstitute} 取得有效聚合根實例
	 */
	private Order(
			OrderId orderId,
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

	/**
	 * <b>[Factory Method] 建立一筆新的秒殺訂單</b>
	 * <p>
	 * 檢核來源事件 ID、使用者 ID 與商品 ID 不變量，自動產生 {@link OrderId}，
	 * 預設狀態為 {@link OrderStatus#PENDING_PAYMENT}，並註冊 {@link OrderCreatedEvent}。
	 * </p>
	 *
	 * @param sourceEventId 觸發建單的來源事件 UUID（不可為 {@code null}）
	 * @param userId        購買者使用者 ID（不可為空白）
	 * @param productId     購買商品業務 ID（不可為空白）
	 * @return 處於待付款狀態的新建 {@link Order} 聚合根
	 * @throws IllegalArgumentException 當任何必填欄位不合法時拋出
	 */
	public static Order create(UUID sourceEventId, String userId, String productId) {
		validateSourceEventId(sourceEventId);
		String normalizedUserId = validateRequiredIdentifier(userId, "使用者 ID");
		String normalizedProductId = validateRequiredIdentifier(productId, "商品 ID");

		OrderId generatedOrderId = OrderId.generate();
		Instant now = Instant.now();

		Order order = new Order(
				generatedOrderId,
				sourceEventId,
				normalizedUserId,
				normalizedProductId,
				OrderStatus.PENDING_PAYMENT,
				now);

		order.registerEvent(new OrderCreatedEvent(
				UUID.randomUUID(),
				generatedOrderId.getValue(),
				sourceEventId,
				normalizedUserId,
				normalizedProductId,
				now));

		return order;
	}

	/**
	 * <b>[Reconstitution Factory] 由持久化儲存還原訂單聚合根</b>
	 * <p>
	 * 專供基礎設施層（如 {@code OrderRepositoryAdapter}）將 {@code OrderEntity} 還原為領域物件，
	 * 不觸發 {@link OrderCreatedEvent}。
	 * </p>
	 *
	 * @param orderId       既有訂單業務編號
	 * @param sourceEventId 來源事件 UUID
	 * @param userId        購買者使用者 ID
	 * @param productId     購買商品業務 ID
	 * @param status        訂單狀態
	 * @param createdAt     建立時間
	 * @return 還原後的 {@link Order} 聚合根
	 */
	public static Order reconstitute(
			OrderId orderId,
			UUID sourceEventId,
			String userId,
			String productId,
			OrderStatus status,
			Instant createdAt) {
		if (orderId == null) {
			throw new IllegalArgumentException("訂單編號不可為 null");
		}
		validateSourceEventId(sourceEventId);
		String normalizedUserId = validateRequiredIdentifier(userId, "使用者 ID");
		String normalizedProductId = validateRequiredIdentifier(productId, "商品 ID");
		if (status == null) {
			throw new IllegalArgumentException("訂單狀態不可為 null");
		}
		if (createdAt == null) {
			throw new IllegalArgumentException("訂單建立時間不可為 null");
		}

		return new Order(orderId, sourceEventId, normalizedUserId, normalizedProductId, status, createdAt);
	}

	/**
	 * <b>[Business Behavior] 將訂單標記為已付款</b>
	 * <p>
	 * 狀態機防禦：僅允許由 {@link OrderStatus#PENDING_PAYMENT} 轉移至 {@link OrderStatus#PAID}，
	 * 成功後註冊 {@link OrderPaidEvent}。
	 * </p>
	 *
	 * @throws InvalidOrderStateException 當訂單目前狀態非待付款時拋出
	 */
	public void markAsPaid() {
		if (this.status != OrderStatus.PENDING_PAYMENT) {
			throw new InvalidOrderStateException("只有待付款的訂單可以進行付款！目前狀態: " + this.status);
		}
		this.status = OrderStatus.PAID;
		registerEvent(new OrderPaidEvent(
				UUID.randomUUID(),
				this.orderId.getValue(),
				this.userId,
				this.productId,
				Instant.now()));
	}

	/**
	 * <b>[Business Behavior] 取消訂單</b>
	 * <p>
	 * 狀態機防禦：已付款（{@link OrderStatus#PAID}）的訂單不可直接取消，須改走退款流程；
	 * 成功取消後註冊 {@link OrderCancelledEvent}。
	 * </p>
	 *
	 * @throws InvalidOrderStateException 當訂單已完成付款時拋出
	 */
	public void cancel() {
		if (this.status == OrderStatus.PAID) {
			throw new InvalidOrderStateException("已付款的訂單無法直接取消，需走退款流程！");
		}
		this.status = OrderStatus.CANCELLED;
		registerEvent(new OrderCancelledEvent(
				UUID.randomUUID(),
				this.orderId.getValue(),
				this.userId,
				this.productId,
				Instant.now()));
	}

	/**
	 * 取得並清空目前累積的領域事件清單
	 *
	 * @return 不可變的領域事件快照清單
	 */
	public List<Object> pullDomainEvents() {
		List<Object> events = Collections.unmodifiableList(new ArrayList<>(this.domainEvents));
		this.domainEvents.clear();
		return events;
	}

	/**
	 * 取得訂單業務編號
	 *
	 * @return {@link OrderId} 值物件
	 */
	public OrderId getOrderId() {
		return orderId;
	}

	/**
	 * 取得來源事件唯一識別碼
	 *
	 * @return 來源事件 UUID
	 */
	public UUID getSourceEventId() {
		return sourceEventId;
	}

	/**
	 * 取得購買者使用者 ID
	 *
	 * @return 使用者 ID
	 */
	public String getUserId() {
		return userId;
	}

	/**
	 * 取得購買商品業務 ID
	 *
	 * @return 商品業務 ID
	 */
	public String getProductId() {
		return productId;
	}

	/**
	 * 取得訂單當前狀態
	 *
	 * @return {@link OrderStatus} 列舉值
	 */
	public OrderStatus getStatus() {
		return status;
	}

	/**
	 * 取得訂單建立時間
	 *
	 * @return 建立時間（UTC）
	 */
	public Instant getCreatedAt() {
		return createdAt;
	}

	private void registerEvent(Object event) {
		this.domainEvents.add(event);
	}

	private static void validateSourceEventId(UUID sourceEventId) {
		if (sourceEventId == null) {
			throw new IllegalArgumentException("來源事件 ID 不可為 null");
		}
	}

	private static String validateRequiredIdentifier(String value, String fieldName) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(fieldName + " 不可為空");
		}
		String trimmed = value.trim();
		if (trimmed.length() > 64) {
			throw new IllegalArgumentException(fieldName + " 長度不可超過 64 字元");
		}
		return trimmed;
	}
}
