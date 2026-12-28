package com.example.demo.domain.product.aggregate.root;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.example.demo.domain.product.aggregate.vo.ProductId;
import com.example.demo.domain.product.aggregate.vo.ProductStatus;
import com.example.demo.domain.product.event.ProductCreatedEvent;
import com.example.demo.domain.product.event.ProductStockWarmedUpEvent;
import com.example.demo.domain.product.event.ProductUpdatedEvent;

/**
 * <b>[Domain Aggregate Root] 商品聚合根（Pure Java DDD）</b>
 * <p>
 * 屬於領域層核心模型，不依賴任何框架、ORM 或序列化套件（零 Spring / JPA / Lombok）。
 * 封裝商品靜態主檔與活動初始庫存配額的核心業務規則，並嚴格遵守<b>動靜分離</b>原則：
 * </p>
 * <ul>
 *   <li><b>靜態主檔與初始配額</b>：由本聚合根維護並持久化至 MySQL，查詢側採旁路緩存（Cache-Aside）加速讀取。</li>
 *   <li><b>即時剩餘庫存</b>：由外層 Redis 原子計數器（{@code inventory:{productId}}）獨立維護，不納入本聚合根即時扣減。</li>
 * </ul>
 */
public class Product {

	/** 商品業務識別碼（Aggregate Identity，唯一且不可變更） */
	private final ProductId productId;

	/** 商品名稱（長度上限 128 字元，不可空白） */
	private String name;

	/** 商品詳細描述（靜態文案） */
	private String description;

	/** 商品售價（不可為 null 或負數） */
	private BigDecimal price;

	/** 商品販售狀態（{@link ProductStatus#ACTIVE} / {@link ProductStatus#INACTIVE}） */
	private ProductStatus status;

	/** 活動初始配置庫存（用於預熱 Redis 動態庫存，非即時剩餘量） */
	private long initialStock;

	/** 商品建立時間（UTC，建立後不可變更） */
	private final Instant createdAt;

	/** 商品最後異動時間（UTC） */
	private Instant updatedAt;

	/** 暫存尚未對外發佈的領域事件佇列 */
	private final List<Object> domainEvents = new ArrayList<>();

	/**
	 * 私有全參數建構子，強制外部一律透過 {@link #create} 或 {@link #reconstitute} 取得有效聚合根實例
	 */
	private Product(
			ProductId productId,
			String name,
			String description,
			BigDecimal price,
			ProductStatus status,
			long initialStock,
			Instant createdAt,
			Instant updatedAt) {
		this.productId = productId;
		this.name = name;
		this.description = description;
		this.price = price;
		this.status = status;
		this.initialStock = initialStock;
		this.createdAt = createdAt;
		this.updatedAt = updatedAt;
	}

	/**
	 * <b>[Factory Method] 建立新商品聚合根</b>
	 * <p>
	 * 檢核所有業務不變量，預設狀態為 {@link ProductStatus#ACTIVE}，並註冊 {@link ProductCreatedEvent}。
	 * </p>
	 *
	 * @param productId    商品業務識別碼
	 * @param name         商品名稱（不可空白，最多 128 字元）
	 * @param description  商品描述（為 {@code null} 時正規化為空字串）
	 * @param price        商品售價（不可為 {@code null} 或負數）
	 * @param initialStock 活動初始配置庫存（不可為負數）
	 * @return 新建的 {@link Product} 聚合根
	 * @throws IllegalArgumentException 當任何領域不變量檢核失敗時拋出
	 */
	public static Product create(
			ProductId productId,
			String name,
			String description,
			BigDecimal price,
			long initialStock) {
		validateProductId(productId);
		String normalizedName = validateAndNormalizeName(name);
		validatePrice(price);
		validateInitialStock(initialStock);

		Instant now = Instant.now();
		Product product = new Product(
				productId,
				normalizedName,
				description != null ? description.trim() : "",
				price,
				ProductStatus.ACTIVE,
				initialStock,
				now,
				now);

		product.registerEvent(new ProductCreatedEvent(
				UUID.randomUUID(),
				productId.getValue(),
				normalizedName,
				price,
				initialStock,
				now));

		return product;
	}

	/**
	 * <b>[Reconstitution Factory] 由持久化儲存還原商品聚合根</b>
	 * <p>
	 * 專供基礎設施層（如 {@code ProductRepositoryAdapter}）將資料庫實體還原為領域物件，
	 * 不觸發 {@link ProductCreatedEvent}。
	 * </p>
	 *
	 * @param productId    商品業務識別碼
	 * @param name         商品名稱
	 * @param description  商品描述
	 * @param price        商品售價
	 * @param status       商品狀態
	 * @param initialStock 活動初始配置庫存
	 * @param createdAt    建立時間
	 * @param updatedAt    最後更新時間
	 * @return 還原後的 {@link Product} 聚合根
	 * @throws IllegalArgumentException 當持久化資料違反領域不變量時拋出
	 */
	public static Product reconstitute(
			ProductId productId,
			String name,
			String description,
			BigDecimal price,
			ProductStatus status,
			long initialStock,
			Instant createdAt,
			Instant updatedAt) {
		validateProductId(productId);
		String normalizedName = validateAndNormalizeName(name);
		validatePrice(price);
		validateStatus(status);
		validateInitialStock(initialStock);

		return new Product(
				productId,
				normalizedName,
				description != null ? description : "",
				price,
				status,
				initialStock,
				createdAt,
				updatedAt);
	}

	/**
	 * <b>[Business Behavior] 更新商品靜態詳情</b>
	 * <p>
	 * 僅變更名稱、描述、售價與上架狀態，嚴格遵守動靜分離、絕不異動活動庫存配置，
	 * 更新後自動刷新 {@code updatedAt} 並註冊 {@link ProductUpdatedEvent}。
	 * </p>
	 *
	 * @param newName        新商品名稱（不可空白，最多 128 字元）
	 * @param newDescription 新商品描述
	 * @param newPrice       新商品售價（不可為負數）
	 * @param newStatus      新商品狀態（不可為 {@code null}）
	 * @throws IllegalArgumentException 當更新參數違反領域不變量時拋出
	 */
	public void updateDetails(
			String newName,
			String newDescription,
			BigDecimal newPrice,
			ProductStatus newStatus) {
		String normalizedName = validateAndNormalizeName(newName);
		validatePrice(newPrice);
		validateStatus(newStatus);

		this.name = normalizedName;
		this.description = newDescription != null ? newDescription.trim() : "";
		this.price = newPrice;
		this.status = newStatus;
		this.updatedAt = Instant.now();

		registerEvent(new ProductUpdatedEvent(
				UUID.randomUUID(),
				this.productId.getValue(),
				this.name,
				this.price,
				this.status,
				this.updatedAt));
	}

	/**
	 * <b>[Business Behavior] 更新活動初始庫存配額並標記預熱</b>
	 * <p>
	 * 供營運於活動開始前調整配額或補貨重置時呼叫，更新 {@code initialStock} 與 {@code updatedAt}，
	 * 並註冊 {@link ProductStockWarmedUpEvent}。
	 * </p>
	 *
	 * @param newInitialStock 新的初始庫存數量（不可小於 0）
	 * @throws IllegalArgumentException 當 {@code newInitialStock < 0} 時拋出
	 */
	public void updateInitialStock(long newInitialStock) {
		validateInitialStock(newInitialStock);
		this.initialStock = newInitialStock;
		this.updatedAt = Instant.now();

		registerEvent(new ProductStockWarmedUpEvent(
				UUID.randomUUID(),
				this.productId.getValue(),
				this.initialStock,
				this.updatedAt));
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
	 * 取得商品業務識別碼
	 *
	 * @return {@link ProductId} 值物件
	 */
	public ProductId getProductId() {
		return productId;
	}

	/**
	 * 取得商品名稱
	 *
	 * @return 商品名稱
	 */
	public String getName() {
		return name;
	}

	/**
	 * 取得商品描述
	 *
	 * @return 商品靜態描述文案
	 */
	public String getDescription() {
		return description;
	}

	/**
	 * 取得商品售價
	 *
	 * @return 商品售價
	 */
	public BigDecimal getPrice() {
		return price;
	}

	/**
	 * 取得商品上架狀態
	 *
	 * @return {@link ProductStatus} 列舉值
	 */
	public ProductStatus getStatus() {
		return status;
	}

	/**
	 * 取得活動初始配置庫存（非即時剩餘量）
	 *
	 * @return 初始配置庫存數量
	 */
	public long getInitialStock() {
		return initialStock;
	}

	/**
	 * 取得商品建立時間
	 *
	 * @return 建立時間（UTC）
	 */
	public Instant getCreatedAt() {
		return createdAt;
	}

	/**
	 * 取得商品最後更新時間
	 *
	 * @return 最後更新時間（UTC）
	 */
	public Instant getUpdatedAt() {
		return updatedAt;
	}

	/**
	 * 內部註冊領域事件至待發佈佇列
	 *
	 * @param event 領域事件實例
	 */
	private void registerEvent(Object event) {
		this.domainEvents.add(event);
	}

	/**
	 * 檢核商品業務識別碼不可為 {@code null}
	 */
	private static void validateProductId(ProductId productId) {
		if (productId == null) {
			throw new IllegalArgumentException("商品 ID 不可為 null");
		}
	}

	/**
	 * 檢核並正規化商品名稱（去除前後空白且長度不超過 128 字元）
	 */
	private static String validateAndNormalizeName(String name) {
		if (name == null || name.isBlank()) {
			throw new IllegalArgumentException("商品名稱不可為空");
		}
		String trimmed = name.trim();
		if (trimmed.length() > 128) {
			throw new IllegalArgumentException("商品名稱長度不可超過 128 字元");
		}
		return trimmed;
	}

	/**
	 * 檢核商品售價不可為 {@code null} 或負數
	 */
	private static void validatePrice(BigDecimal price) {
		if (price == null || price.compareTo(BigDecimal.ZERO) < 0) {
			throw new IllegalArgumentException("商品售價不可為空或小於 0");
		}
	}

	/**
	 * 檢核商品狀態不可為 {@code null}
	 */
	private static void validateStatus(ProductStatus status) {
		if (status == null) {
			throw new IllegalArgumentException("商品狀態不可為 null");
		}
	}

	/**
	 * 檢核活動初始庫存不可小於 0
	 */
	private static void validateInitialStock(long initialStock) {
		if (initialStock < 0) {
			throw new IllegalArgumentException("商品初始庫存不可小於 0");
		}
	}
}
