package com.example.demo.application.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.example.demo.application.assembler.ProductDtoAssembler;
import com.example.demo.application.contract.command.CreateProductCommand;
import com.example.demo.application.contract.command.UpdateProductCommand;
import com.example.demo.application.contract.command.WarmupProductStockCommand;
import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.dto.ProductStockGottenResult;
import com.example.demo.application.port.in.CreateProductUseCase;
import com.example.demo.application.port.in.UpdateProductUseCase;
import com.example.demo.application.port.in.WarmupProductStockUseCase;
import com.example.demo.application.port.out.CacheStateManagerPort;
import com.example.demo.application.port.out.ProductRepositoryPort;
import com.example.demo.domain.product.aggregate.root.Product;
import com.example.demo.domain.product.aggregate.vo.ProductId;
import com.example.demo.domain.product.exception.ProductAlreadyExistsException;
import com.example.demo.domain.product.exception.ProductNotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Application Command Service] 商品寫入與快取淘汰服務</b>
 * <p>
 * 實作 CQRS 寫入側使用案例，嚴格遵循「先更新資料庫，待交易提交（afterCommit）後再刪除快取」的旁路緩存一致性準則，
 * 並落實動靜分離：更新靜態主檔時絕不覆寫進行中的秒殺即時庫存。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
class ProductCommandService implements CreateProductUseCase, UpdateProductUseCase, WarmupProductStockUseCase {

	static final String DETAIL_CACHE_KEY_PREFIX = "cache:product:detail:";
	static final String INVENTORY_KEY_PREFIX = "inventory:";

	private final ProductRepositoryPort productRepository;
	private final CacheStateManagerPort cacheStateManager;
	private final ProductDtoAssembler assembler;

	/**
	 * 建立商品主檔，並於交易提交後清除可能殘留的防穿透空值哨兵且自動預熱 Redis 即時庫存
	 *
	 * @param command 建立商品命令
	 * @return 新建完成之商品詳情與預熱庫存結果
	 * @throws ProductAlreadyExistsException 當商品識別碼已存在時拋出
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public ProductGottenResult create(CreateProductCommand command) {
		ProductId productId = ProductId.of(command.productId());
		if (productRepository.existsByProductId(productId)) {
			throw new ProductAlreadyExistsException(productId.getValue());
		}

		Product newProduct = Product.create(
				productId,
				command.name(),
				command.description(),
				command.price(),
				command.initialStock());

		Product savedProduct = productRepository.save(newProduct);
		String rawProductId = savedProduct.getProductId().getValue();
		long initialStock = savedProduct.getInitialStock();

		runAfterCommit(() -> {
			// 清除可能因先前查無商品而寫入的空值哨兵，讓新建商品立即生效
			cacheStateManager.deleteKey(detailCacheKey(rawProductId));
			// 自動預熱 Redis 動態庫存計數器，與秒殺搶購流程無縫銜接
			cacheStateManager.initAtomicLong(inventoryKey(rawProductId), initialStock);
			log.info("商品 [{}] 建立提交完成：已清除空值哨兵並預熱初始庫存 [{}]。", rawProductId, initialStock);
		});

		return assembler.toGottenResult(savedProduct, initialStock);
	}

	/**
	 * 更新商品靜態資訊，並於交易提交後僅刪除靜態詳情快取（絕不異動即時庫存）
	 *
	 * @param command 更新商品命令
	 * @return 更新後的商品詳情與當前即時庫存
	 * @throws ProductNotFoundException 當商品不存在時拋出
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public ProductGottenResult update(UpdateProductCommand command) {
		ProductId productId = ProductId.of(command.productId());
		Product product = productRepository.findByProductId(productId)
				.orElseThrow(() -> new ProductNotFoundException(productId.getValue()));

		product.updateDetails(
				command.name(),
				command.description(),
				command.price(),
				command.status());

		Product savedProduct = productRepository.save(product);
		String rawProductId = savedProduct.getProductId().getValue();

		runAfterCommit(() -> {
			// 旁路緩存標準寫入策略：DB 提交後刪除靜態快取，不碰動態庫存鍵
			cacheStateManager.deleteKey(detailCacheKey(rawProductId));
			log.info("商品 [{}] 靜態資訊更新提交完成：已淘汰靜態快取（動態庫存維持不變）。", rawProductId);
		});

		Long rawStock = cacheStateManager.getAtomicLong(inventoryKey(rawProductId));
		long availableStock = rawStock == null ? 0L : Math.max(0L, rawStock);
		return assembler.toGottenResult(savedProduct, availableStock);
	}

	/**
	 * 顯式預熱或補貨重置 Redis 即時庫存
	 *
	 * @param command 預熱庫存命令
	 * @return 預熱後的即時庫存狀態
	 * @throws ProductNotFoundException 當商品不存在時拋出
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public ProductStockGottenResult warmup(WarmupProductStockCommand command) {
		ProductId productId = ProductId.of(command.productId());
		Product product = productRepository.findByProductId(productId)
				.orElseThrow(() -> new ProductNotFoundException(productId.getValue()));

		boolean initialStockChanged = false;
		long targetStock;
		if (command.stock() != null) {
			product.updateInitialStock(command.stock());
			productRepository.save(product);
			targetStock = product.getInitialStock();
			initialStockChanged = true;
		} else {
			targetStock = product.getInitialStock();
		}

		String rawProductId = product.getProductId().getValue();
		boolean shouldInvalidateDetailCache = initialStockChanged;

		runAfterCommit(() -> {
			cacheStateManager.initAtomicLong(inventoryKey(rawProductId), targetStock);
			if (shouldInvalidateDetailCache) {
				cacheStateManager.deleteKey(detailCacheKey(rawProductId));
			}
			log.info("商品 [{}] 庫存預熱完成：Redis 即時庫存已設為 [{}]。", rawProductId, targetStock);
		});

		return assembler.toStockResult(rawProductId, targetStock);
	}

	private void runAfterCommit(Runnable action) {
		if (TransactionSynchronizationManager.isSynchronizationActive()) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					action.run();
				}
			});
		} else {
			action.run();
		}
	}

	private String detailCacheKey(String productId) {
		return DETAIL_CACHE_KEY_PREFIX + productId;
	}

	private String inventoryKey(String productId) {
		return INVENTORY_KEY_PREFIX + productId;
	}
}
