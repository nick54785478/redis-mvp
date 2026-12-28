package com.example.demo.infra.persistence.product.entity;

import java.math.BigDecimal;
import java.time.Instant;

import com.example.demo.domain.product.aggregate.vo.ProductStatus;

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
 * <b>[Infrastructure Persistence Entity] 商品資料表映射實體</b>
 * <p>
 * 僅供基礎設施層 JPA / Hibernate 存取關聯式資料庫使用，嚴禁暴露至 Domain 或 Application 層。
 * </p>
 */
@Entity
@Table(name = "products")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ProductEntity {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "product_id", nullable = false, unique = true, length = 64)
	private String productId;

	@Column(name = "name", nullable = false, length = 128)
	private String name;

	@Column(name = "description", length = 1024)
	private String description;

	@Column(name = "price", nullable = false, precision = 12, scale = 2)
	private BigDecimal price;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 32)
	private ProductStatus status;

	@Column(name = "initial_stock", nullable = false)
	private long initialStock;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	/**
	 * 建立新商品持久化實體（供 Adapter 映射使用）
	 *
	 * @param productId    商品業務識別碼
	 * @param name         商品名稱
	 * @param description  商品描述
	 * @param price        商品售價
	 * @param status       商品狀態
	 * @param initialStock 活動初始配置庫存
	 * @param createdAt    建立時間
	 * @param updatedAt    最後更新時間
	 */
	public ProductEntity(
			String productId,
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
}
