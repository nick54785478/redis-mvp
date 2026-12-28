package com.example.demo.application.service;

import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.example.demo.application.assembler.ProductDtoAssembler;
import com.example.demo.application.contract.dto.ProductCacheSnapshot;
import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.dto.ProductStockGottenResult;
import com.example.demo.application.port.in.GetProductStockUseCase;
import com.example.demo.application.port.in.GetProductUseCase;
import com.example.demo.application.port.out.CacheStateManagerPort;
import com.example.demo.application.port.out.DistributedLockerPort;
import com.example.demo.application.port.out.ProductRepositoryPort;
import com.example.demo.application.contract.query.GetProductQuery;
import com.example.demo.application.contract.query.GetProductStockQuery;
import com.example.demo.domain.product.aggregate.root.Product;
import com.example.demo.domain.product.aggregate.vo.ProductId;
import com.example.demo.domain.product.exception.ProductNotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Application Query Service] 商品動靜分離查詢服務</b>
 * <p>
 * 實作 CQRS 讀取側使用案例：
 * <ul>
 *   <li><b>靜態商品詳情</b>：採用旁路緩存（Cache-Aside）+ 分散式鎖雙重檢查鎖（防擊穿）+ 空值哨兵快取（防穿透）+ 隨機 TTL（防雪崩）。</li>
 *   <li><b>動態即時庫存</b>：獨立讀取 Redis 原子計數器（{@code inventory:{productId}}），讀路徑絕不自動回填初始庫存，並將負數安全正規化為 0。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
class ProductQueryService implements GetProductUseCase, GetProductStockUseCase {

	private static final String DETAIL_LOCK_KEY_PREFIX = "lock:cache:product:detail:";

	/** 正常商品快取基礎存活時間：600 秒（10 分鐘） */
	private static final long BASE_CACHE_TTL_SECONDS = 600L;

	/** 防雪崩隨機偏移上限（含）：0 ~ 180 秒 */
	private static final long JITTER_TTL_MAX_SECONDS = 180L;

	/** 防穿透空值哨兵存活時間：60 秒 */
	private static final long NULL_CACHE_TTL_SECONDS = 60L;

	/** 防擊穿分散式鎖等待與持有租約時間 */
	private static final long LOCK_WAIT_SECONDS = 3L;
	private static final long LOCK_LEASE_SECONDS = 5L;

	private final ProductRepositoryPort productRepository;
	private final CacheStateManagerPort cacheStateManager;
	private final DistributedLockerPort distributedLocker;
	private final ProductDtoAssembler assembler;

	/**
	 * 查詢商品詳情（動靜組裝：靜態快取詳情 + Redis 動態即時庫存）
	 *
	 * @param query 查詢商品詳情物件
	 * @return 組裝完成的商品詳情與即時剩餘庫存
	 * @throws ProductNotFoundException 當商品不存在（或命中空值哨兵）時拋出
	 */
	@Override
	public ProductGottenResult getProduct(GetProductQuery query) {
		ProductId productId = ProductId.of(query.productId());
		ProductCacheSnapshot snapshot = loadStaticProductSnapshot(productId);
		long availableStock = readAvailableStock(productId.getValue());
		return assembler.toGottenResult(snapshot, availableStock);
	}

	/**
	 * 僅查詢商品動態即時庫存（仍受靜態快取與空值哨兵保護，避免不存在商品穿透 DB）
	 *
	 * @param query 查詢商品即時庫存物件
	 * @return 即時庫存與售完狀態
	 * @throws ProductNotFoundException 當商品不存在時拋出
	 */
	@Override
	public ProductStockGottenResult getProductStock(GetProductStockQuery query) {
		ProductId productId = ProductId.of(query.productId());
		// 確認商品有效（走靜態快取與空值哨兵，不額外打 DB）
		loadStaticProductSnapshot(productId);
		long availableStock = readAvailableStock(productId.getValue());
		return assembler.toStockResult(productId.getValue(), availableStock);
	}

	/**
	 * <b>旁路緩存核心讀取：Cache-Aside + DCL 防擊穿 + 空值哨兵防穿透 + Jitter 防雪崩</b>
	 */
	private ProductCacheSnapshot loadStaticProductSnapshot(ProductId productId) {
		String rawId = productId.getValue();
		String cacheKey = ProductCommandService.DETAIL_CACHE_KEY_PREFIX + rawId;

		// 1. 第一次查詢快取（Fast Path）
		ProductCacheSnapshot cached = cacheStateManager.getValue(cacheKey);
		if (cached != null) {
			return unwrapOrThrowNotFound(cached, rawId);
		}

		// 2. Cache Miss：獲取商品專屬分散式鎖，防止高併發擊穿資料庫
		String lockKey = DETAIL_LOCK_KEY_PREFIX + rawId;
		ProductCacheSnapshot loaded = distributedLocker.executeWithLock(
				lockKey,
				LOCK_WAIT_SECONDS,
				LOCK_LEASE_SECONDS,
				TimeUnit.SECONDS,
				() -> {
					// 3. 取得鎖後執行第二次檢查（Double-Check Locking）
					ProductCacheSnapshot secondCheck = cacheStateManager.getValue(cacheKey);
					if (secondCheck != null) {
						log.debug("商品 [{}] 雙重檢查命中快取，略過資料庫回源。", rawId);
						return secondCheck;
					}

					// 4. 確認仍為 Miss，由單一執行緒回源查詢資料庫
					Optional<Product> productOpt = productRepository.findByProductId(productId);
					if (productOpt.isPresent()) {
						ProductCacheSnapshot snapshot = assembler.toCacheSnapshot(productOpt.get());
						long ttlWithJitter = BASE_CACHE_TTL_SECONDS
								+ ThreadLocalRandom.current().nextLong(0L, JITTER_TTL_MAX_SECONDS + 1L);
						cacheStateManager.setValue(cacheKey, snapshot, ttlWithJitter, TimeUnit.SECONDS);
						log.debug("商品 [{}] 回源重建快取成功，TTL: {} 秒。", rawId, ttlWithJitter);
						return snapshot;
					}

					// 5. 資料庫查無此商品：寫入短 TTL 空值哨兵，防止惡意查詢穿透資料庫
					ProductCacheSnapshot notFoundSnapshot = assembler.toNotFoundSnapshot(rawId);
					cacheStateManager.setValue(cacheKey, notFoundSnapshot, NULL_CACHE_TTL_SECONDS, TimeUnit.SECONDS);
					log.warn("商品 [{}] 不存在，已寫入防穿透空值哨兵快取（TTL: {} 秒）。", rawId, NULL_CACHE_TTL_SECONDS);
					return notFoundSnapshot;
				});

		return unwrapOrThrowNotFound(loaded, rawId);
	}

	private ProductCacheSnapshot unwrapOrThrowNotFound(ProductCacheSnapshot snapshot, String rawId) {
		if (snapshot.missing()) {
			throw new ProductNotFoundException(rawId);
		}
		return snapshot;
	}

	/**
	 * 讀取 Redis 即時庫存並進行安全正規化（讀路徑絕不自動回填初始庫存）
	 */
	private long readAvailableStock(String rawProductId) {
		String inventoryKey = ProductCommandService.INVENTORY_KEY_PREFIX + rawProductId;
		Long rawStock = cacheStateManager.getAtomicLong(inventoryKey);
		if (rawStock == null) {
			log.warn("商品 [{}] 的 Redis 動態庫存鍵 [{}] 尚未預熱，安全回傳 0（請透過建立或預熱 API 初始化）。",
					rawProductId, inventoryKey);
			return 0L;
		}
		return Math.max(0L, rawStock);
	}
}
