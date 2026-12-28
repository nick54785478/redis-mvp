package com.example.demo.iface.rest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.dto.ProductStockGottenResult;
import com.example.demo.application.port.in.CreateProductUseCase;
import com.example.demo.application.port.in.GetProductStockUseCase;
import com.example.demo.application.port.in.GetProductUseCase;
import com.example.demo.application.port.in.UpdateProductUseCase;
import com.example.demo.application.port.in.WarmupProductStockUseCase;
import com.example.demo.iface.assembler.ProductResourceAssembler;
import com.example.demo.iface.resource.in.CreateProductResource;
import com.example.demo.iface.resource.in.UpdateProductResource;
import com.example.demo.iface.resource.in.WarmupProductStockResource;
import com.example.demo.iface.resource.out.ProductCreatedResource;
import com.example.demo.iface.resource.out.ProductRetrievedResource;
import com.example.demo.iface.resource.out.ProductStockRetrievedResource;
import com.example.demo.iface.resource.out.ProductUpdatedResource;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Driving Adapter] 商品管理與動靜分離查詢 Web 控制器</b>
 * <p>
 * 提供商品主檔 CRUD（旁路緩存 Cache-Aside）以及獨立的動態即時庫存查詢與預熱端點。
 * 僅依賴應用層 Inbound Ports（UseCases）與 {@link ProductResourceAssembler}。
 * </p>
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/v1/products")
@RequiredArgsConstructor
public class ProductController {

	private final CreateProductUseCase createProductUseCase;
	private final UpdateProductUseCase updateProductUseCase;
	private final WarmupProductStockUseCase warmupProductStockUseCase;
	private final GetProductUseCase getProductUseCase;
	private final GetProductStockUseCase getProductStockUseCase;
	private final ProductResourceAssembler assembler;

	/**
	 * 建立新商品並自動預熱 Redis 初始庫存
	 *
	 * @param resource 建立商品請求載體
	 * @return HTTP 201 與新建商品資訊
	 */
	@PostMapping
	public ResponseEntity<ProductCreatedResource> createProduct(@Valid @RequestBody CreateProductResource resource) {
		log.info("收到建立商品請求 - ProductId: [{}], InitialStock: [{}]", resource.productId(), resource.initialStock());
		ProductGottenResult result = createProductUseCase.create(assembler.toCreateCommand(resource));
		return ResponseEntity.status(HttpStatus.CREATED).body(assembler.toCreatedResource(result));
	}

	/**
	 * 查詢商品詳情（動靜組裝：靜態快取詳情 + Redis 動態即時庫存）
	 *
	 * @param productId 商品業務識別碼
	 * @return HTTP 200 與組裝後的商品詳情
	 */
	@GetMapping("/{productId}")
	public ResponseEntity<ProductRetrievedResource> getProduct(@PathVariable String productId) {
		ProductGottenResult result = getProductUseCase.getProduct(assembler.toGetQuery(productId));
		return ResponseEntity.ok(assembler.toRetrievedResource(result));
	}

	/**
	 * 更新商品靜態資訊（提交後僅刪除靜態快取，不異動即時庫存）
	 *
	 * @param productId 商品業務識別碼
	 * @param resource  更新商品請求載體
	 * @return HTTP 200 與更新後的商品資訊
	 */
	@PutMapping("/{productId}")
	public ResponseEntity<ProductUpdatedResource> updateProduct(
			@PathVariable String productId,
			@Valid @RequestBody UpdateProductResource resource) {
		log.info("收到更新商品靜態資訊請求 - ProductId: [{}]", productId);
		ProductGottenResult result = updateProductUseCase.update(assembler.toUpdateCommand(productId, resource));
		return ResponseEntity.ok(assembler.toUpdatedResource(result));
	}

	/**
	 * 僅查詢商品動態即時庫存（動靜分離純動態端點）
	 *
	 * @param productId 商品業務識別碼
	 * @return HTTP 200 與即時庫存狀態
	 */
	@GetMapping("/{productId}/stock")
	public ResponseEntity<ProductStockRetrievedResource> getProductStock(@PathVariable String productId) {
		ProductStockGottenResult result = getProductStockUseCase.getProductStock(assembler.toGetStockQuery(productId));
		return ResponseEntity.ok(assembler.toStockRetrievedResource(result));
	}

	/**
	 * 顯式預熱或補貨重置商品 Redis 即時庫存
	 *
	 * @param productId 商品業務識別碼
	 * @param resource  預熱庫存請求載體（可省略 Body 以沿用既有初始庫存）
	 * @return HTTP 200 與預熱後的即時庫存狀態
	 */
	@PostMapping("/{productId}/stock/warmup")
	public ResponseEntity<ProductStockRetrievedResource> warmupProductStock(
			@PathVariable String productId,
			@Valid @RequestBody(required = false) WarmupProductStockResource resource) {
		log.info("收到預熱商品庫存請求 - ProductId: [{}], Stock: [{}]", productId,
				resource != null ? resource.stock() : "default(initialStock)");
		ProductStockGottenResult result = warmupProductStockUseCase
				.warmup(assembler.toWarmupCommand(productId, resource));
		return ResponseEntity.ok(assembler.toStockRetrievedResource(result));
	}
}
