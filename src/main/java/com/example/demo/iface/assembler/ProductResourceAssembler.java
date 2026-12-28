package com.example.demo.iface.assembler;

import org.springframework.stereotype.Component;

import com.example.demo.application.contract.command.CreateProductCommand;
import com.example.demo.application.contract.command.UpdateProductCommand;
import com.example.demo.application.contract.command.WarmupProductStockCommand;
import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.dto.ProductStockGottenResult;
import com.example.demo.application.contract.query.GetProductQuery;
import com.example.demo.application.contract.query.GetProductStockQuery;
import com.example.demo.iface.resource.in.CreateProductResource;
import com.example.demo.iface.resource.in.UpdateProductResource;
import com.example.demo.iface.resource.in.WarmupProductStockResource;
import com.example.demo.iface.resource.out.ProductCreatedResource;
import com.example.demo.iface.resource.out.ProductRetrievedResource;
import com.example.demo.iface.resource.out.ProductStockRetrievedResource;
import com.example.demo.iface.resource.out.ProductUpdatedResource;

/**
 * <b>[Presentation Assembler] 商品表現層防腐轉換器</b>
 * <p>
 * 負責在 HTTP Resource 與 Application Command / Query / Result 之間執行轉換，
 * 讓所有 Request / Response Resource 維持純資料載體（Pure Data Carrier）。
 * </p>
 */
@Component
public class ProductResourceAssembler {

	/**
	 * 將建立商品請求載體轉換為應用層命令
	 *
	 * @param resource 建立商品請求載體
	 * @return {@link CreateProductCommand}
	 */
	public CreateProductCommand toCreateCommand(CreateProductResource resource) {
		return new CreateProductCommand(
				resource.productId(),
				resource.name(),
				resource.description(),
				resource.price(),
				resource.initialStock());
	}

	/**
	 * 將更新商品請求載體轉換為應用層命令
	 *
	 * @param productId 路徑參數商品業務識別碼
	 * @param resource  更新商品請求載體
	 * @return {@link UpdateProductCommand}
	 */
	public UpdateProductCommand toUpdateCommand(String productId, UpdateProductResource resource) {
		return new UpdateProductCommand(
				productId,
				resource.name(),
				resource.description(),
				resource.price(),
				resource.status());
	}

	/**
	 * 將預熱庫存請求載體轉換為應用層命令
	 *
	 * @param productId 路徑參數商品業務識別碼
	 * @param resource  預熱庫存請求載體（可為 {@code null}）
	 * @return {@link WarmupProductStockCommand}
	 */
	public WarmupProductStockCommand toWarmupCommand(String productId, WarmupProductStockResource resource) {
		Long targetStock = resource != null ? resource.stock() : null;
		return new WarmupProductStockCommand(productId, targetStock);
	}

	/**
	 * 建立查詢商品詳情物件
	 *
	 * @param productId 商品業務識別碼
	 * @return {@link GetProductQuery}
	 */
	public GetProductQuery toGetQuery(String productId) {
		return new GetProductQuery(productId);
	}

	/**
	 * 建立查詢商品即時庫存物件
	 *
	 * @param productId 商品業務識別碼
	 * @return {@link GetProductStockQuery}
	 */
	public GetProductStockQuery toGetStockQuery(String productId) {
		return new GetProductStockQuery(productId);
	}

	/**
	 * 將商品查詢結果轉換為建立成功回應載體
	 *
	 * @param result 應用層商品結果
	 * @return {@link ProductCreatedResource}
	 */
	public ProductCreatedResource toCreatedResource(ProductGottenResult result) {
		return new ProductCreatedResource(
				result.productId(),
				result.name(),
				result.description(),
				result.price(),
				result.status().name(),
				result.initialStock(),
				result.availableStock(),
				result.soldOut(),
				result.createdAt());
	}

	/**
	 * 將商品查詢結果轉換為更新成功回應載體
	 *
	 * @param result 應用層商品結果
	 * @return {@link ProductUpdatedResource}
	 */
	public ProductUpdatedResource toUpdatedResource(ProductGottenResult result) {
		return new ProductUpdatedResource(
				result.productId(),
				result.name(),
				result.description(),
				result.price(),
				result.status().name(),
				result.initialStock(),
				result.availableStock(),
				result.soldOut(),
				result.updatedAt());
	}

	/**
	 * 將商品查詢結果轉換為詳情查詢回應載體
	 *
	 * @param result 應用層商品結果
	 * @return {@link ProductRetrievedResource}
	 */
	public ProductRetrievedResource toRetrievedResource(ProductGottenResult result) {
		return new ProductRetrievedResource(
				result.productId(),
				result.name(),
				result.description(),
				result.price(),
				result.status().name(),
				result.initialStock(),
				result.availableStock(),
				result.soldOut(),
				result.createdAt(),
				result.updatedAt());
	}

	/**
	 * 將即時庫存查詢結果轉換為回應載體
	 *
	 * @param result 應用層即時庫存結果
	 * @return {@link ProductStockRetrievedResource}
	 */
	public ProductStockRetrievedResource toStockRetrievedResource(ProductStockGottenResult result) {
		return new ProductStockRetrievedResource(
				result.productId(),
				result.availableStock(),
				result.soldOut());
	}
}
