package com.example.demo.infra.adapter;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.ProductRepositoryPort;
import com.example.demo.domain.product.aggregate.root.Product;
import com.example.demo.domain.product.aggregate.vo.ProductId;
import com.example.demo.infra.persistence.product.entity.ProductEntity;
import com.example.demo.infra.persistence.product.repository.ProductJpaRepository;

import lombok.RequiredArgsConstructor;

/**
 * <b>[Infrastructure Outbound Adapter] 商品儲存庫適配器</b>
 * <p>
 * 實作 {@link ProductRepositoryPort}，負責在純 Java 領域聚合根（{@link Product}）
 * 與 JPA 持久化實體（{@link ProductEntity}）之間進行雙向映射，完成資料庫存取隔離。
 * </p>
 */
@Component
@RequiredArgsConstructor
class ProductRepositoryAdapter implements ProductRepositoryPort {

	private final ProductJpaRepository productJpaRepository;

	@Override
	public Product save(Product product) {
		String rawProductId = product.getProductId().getValue();
		ProductEntity entity = productJpaRepository.findByProductId(rawProductId)
				.map(existing -> {
					existing.setName(product.getName());
					existing.setDescription(product.getDescription());
					existing.setPrice(product.getPrice());
					existing.setStatus(product.getStatus());
					existing.setInitialStock(product.getInitialStock());
					existing.setUpdatedAt(product.getUpdatedAt());
					return existing;
				})
				.orElseGet(() -> new ProductEntity(
						rawProductId,
						product.getName(),
						product.getDescription(),
						product.getPrice(),
						product.getStatus(),
						product.getInitialStock(),
						product.getCreatedAt(),
						product.getUpdatedAt()));

		ProductEntity saved = productJpaRepository.save(entity);
		return toDomain(saved);
	}

	@Override
	public Optional<Product> findByProductId(ProductId productId) {
		return productJpaRepository.findByProductId(productId.getValue()).map(this::toDomain);
	}

	@Override
	public boolean existsByProductId(ProductId productId) {
		return productJpaRepository.existsByProductId(productId.getValue());
	}

	private Product toDomain(ProductEntity entity) {
		return Product.reconstitute(
				ProductId.of(entity.getProductId()),
				entity.getName(),
				entity.getDescription(),
				entity.getPrice(),
				entity.getStatus(),
				entity.getInitialStock(),
				entity.getCreatedAt(),
				entity.getUpdatedAt());
	}
}
