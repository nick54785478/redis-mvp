package com.example.demo.application.port.out;

import java.util.Optional;

import com.example.demo.domain.product.aggregate.root.Product;
import com.example.demo.domain.product.aggregate.vo.ProductId;

/**
 * <b>[Application Outbound Port] 商品持久化儲存庫接口</b>
 * <p>
 * 定義應用層對 {@link Product} 聚合根的持久化操作合約，徹底隔離底層 JPA 與資料庫技術細節。
 * </p>
 */
public interface ProductRepositoryPort {

	/**
	 * 儲存或更新商品聚合根
	 *
	 * @param product 欲持久化的商品聚合根
	 * @return 持久化後的商品聚合根
	 */
	Product save(Product product);

	/**
	 * 依據商品業務識別碼查詢商品聚合根
	 *
	 * @param productId 商品業務識別碼
	 * @return 若存在回傳包含 {@link Product} 的 {@link Optional}；否則回傳 {@link Optional#empty()}
	 */
	Optional<Product> findByProductId(ProductId productId);

	/**
	 * 檢查指定商品業務識別碼是否已存在
	 *
	 * @param productId 商品業務識別碼
	 * @return 若已存在回傳 {@code true}，否則回傳 {@code false}
	 */
	boolean existsByProductId(ProductId productId);
}
