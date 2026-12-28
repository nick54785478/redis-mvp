package com.example.demo.application.assembler;

import org.springframework.stereotype.Component;

import com.example.demo.application.contract.dto.ProductCacheSnapshot;
import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.dto.ProductStockGottenResult;
import com.example.demo.domain.product.aggregate.root.Product;
import com.example.demo.domain.product.aggregate.vo.ProductStatus;

/**
 * <b>[Application Assembler] 商品應用層資料轉換器</b>
 * <p>
 * 承擔領域聚合根（{@link Product}）、靜態快取快照（{@link ProductCacheSnapshot}）與應用層回傳載體之間的轉換，
 * 確保所有 DTO 維持純資料載體（Pure Data Carrier）單一職責。
 * </p>
 */
@Component
public class ProductDtoAssembler {

	/**
	 * 將 {@link Product} 領域聚合根轉換為可寫入 Redis 的靜態快取快照（不含即時庫存）
	 *
	 * @param product 商品領域聚合根
	 * @return 有效商品之 {@link ProductCacheSnapshot}
	 */
	public ProductCacheSnapshot toCacheSnapshot(Product product) {
		return new ProductCacheSnapshot(
				false,
				product.getProductId().getValue(),
				product.getName(),
				product.getDescription(),
				product.getPrice(),
				product.getStatus().name(),
				product.getInitialStock(),
				product.getCreatedAt(),
				product.getUpdatedAt());
	}

	/**
	 * 建立防快取穿透專用之空值哨兵快照
	 *
	 * @param productId 查無資料的商品業務識別碼
	 * @return {@code missing = true} 之空值哨兵 {@link ProductCacheSnapshot}
	 */
	public ProductCacheSnapshot toNotFoundSnapshot(String productId) {
		return new ProductCacheSnapshot(
				true,
				productId,
				null,
				null,
				null,
				null,
				0L,
				null,
				null);
	}

	/**
	 * 將商品領域聚合根與動態即時庫存組裝為 {@link ProductGottenResult}
	 *
	 * @param product        商品領域聚合根
	 * @param availableStock 正規化後的即時剩餘庫存（{@code >= 0}）
	 * @return 組裝後的商品查詢結果
	 */
	public ProductGottenResult toGottenResult(Product product, long availableStock) {
		long normalizedStock = Math.max(0L, availableStock);
		return new ProductGottenResult(
				product.getProductId().getValue(),
				product.getName(),
				product.getDescription(),
				product.getPrice(),
				product.getStatus(),
				product.getInitialStock(),
				normalizedStock,
				normalizedStock <= 0L,
				product.getCreatedAt(),
				product.getUpdatedAt());
	}

	/**
	 * 將靜態快取快照與動態即時庫存組裝為 {@link ProductGottenResult}
	 *
	 * @param snapshot       靜態商品快取快照
	 * @param availableStock 正規化後的即時剩餘庫存（{@code >= 0}）
	 * @return 組裝後的商品查詢結果
	 */
	public ProductGottenResult toGottenResult(ProductCacheSnapshot snapshot, long availableStock) {
		long normalizedStock = Math.max(0L, availableStock);
		return new ProductGottenResult(
				snapshot.productId(),
				snapshot.name(),
				snapshot.description(),
				snapshot.price(),
				ProductStatus.valueOf(snapshot.status()),
				snapshot.initialStock(),
				normalizedStock,
				normalizedStock <= 0L,
				snapshot.createdAt(),
				snapshot.updatedAt());
	}

	/**
	 * 組裝純動態即時庫存查詢結果
	 *
	 * @param productId      商品業務識別碼
	 * @param availableStock 正規化後的即時剩餘庫存（{@code >= 0}）
	 * @return 即時庫存查詢結果
	 */
	public ProductStockGottenResult toStockResult(String productId, long availableStock) {
		long normalizedStock = Math.max(0L, availableStock);
		return new ProductStockGottenResult(
				productId,
				normalizedStock,
				normalizedStock <= 0L);
	}
}
