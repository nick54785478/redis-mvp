package com.example.demo.infra.persistence.product.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.demo.infra.persistence.product.entity.ProductEntity;

/**
 * <b>[Infrastructure Repository] 商品 Spring Data JPA 儲存庫</b>
 * <p>
 * 僅由基礎設施層的 {@code ProductRepositoryAdapter} 協調呼叫，不直接對應用層暴露。
 * </p>
 */
@Repository
public interface ProductJpaRepository extends JpaRepository<ProductEntity, Long> {

	/**
	 * 依據商品業務識別碼查詢持久化實體
	 *
	 * @param productId 商品業務識別碼
	 * @return 對應之 {@link ProductEntity}
	 */
	Optional<ProductEntity> findByProductId(String productId);

	/**
	 * 檢查指定商品業務識別碼是否存在
	 *
	 * @param productId 商品業務識別碼
	 * @return 若存在回傳 {@code true}
	 */
	boolean existsByProductId(String productId);
}
