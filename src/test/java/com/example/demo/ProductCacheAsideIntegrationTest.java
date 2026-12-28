package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import com.example.demo.application.contract.command.CreateProductCommand;
import com.example.demo.application.contract.command.UpdateProductCommand;
import com.example.demo.application.contract.command.WarmupProductStockCommand;
import com.example.demo.application.contract.dto.ProductCacheSnapshot;
import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.dto.ProductStockGottenResult;
import com.example.demo.application.port.in.CreateProductUseCase;
import com.example.demo.application.port.in.GetProductStockUseCase;
import com.example.demo.application.port.in.GetProductUseCase;
import com.example.demo.application.port.in.PurchaseLimitedItemUseCase;
import com.example.demo.application.port.in.UpdateProductUseCase;
import com.example.demo.application.port.in.WarmupProductStockUseCase;
import com.example.demo.application.port.out.ProductRepositoryPort;
import com.example.demo.application.contract.query.GetProductQuery;
import com.example.demo.application.contract.query.GetProductStockQuery;
import com.example.demo.domain.product.aggregate.vo.ProductId;
import com.example.demo.domain.product.aggregate.vo.ProductStatus;
import com.example.demo.domain.product.exception.ProductAlreadyExistsException;
import com.example.demo.domain.product.exception.ProductNotFoundException;
import com.example.demo.iface.resource.in.CreateProductResource;
import com.example.demo.iface.resource.in.UpdateProductResource;
import com.example.demo.iface.resource.in.WarmupProductStockResource;
import com.example.demo.infra.persistence.product.repository.ProductJpaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Integration Test] Product 動靜分離與旁路緩存（Cache-Aside）防護機制整合測試</b>
 * <p>
 * 驗證 Cache-Aside 基本流程、防快取穿透（空值哨兵）、防快取擊穿（50 併發 DCL）、
 * 防快取雪崩（隨機 TTL Jitter）、交易提交後淘汰快取，以及動靜分離與秒殺扣減整合行為。
 * </p>
 */
@Slf4j
@SpringBootTest
@AutoConfigureMockMvc
class ProductCacheAsideIntegrationTest {

	private static final String DETAIL_CACHE_PREFIX = "cache:product:detail:";
	private static final String DETAIL_LOCK_PREFIX = "lock:cache:product:detail:";
	private static final String INVENTORY_PREFIX = "inventory:";

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private CreateProductUseCase createProductUseCase;

	@Autowired
	private UpdateProductUseCase updateProductUseCase;

	@Autowired
	private WarmupProductStockUseCase warmupProductStockUseCase;

	@Autowired
	private GetProductUseCase getProductUseCase;

	@Autowired
	private GetProductStockUseCase getProductStockUseCase;

	@Autowired
	private PurchaseLimitedItemUseCase purchaseLimitedItemUseCase;

	@Autowired
	private ProductJpaRepository productJpaRepository;

	@Autowired
	private RedissonClient redissonClient;

	@MockitoSpyBean
	private ProductRepositoryPort productRepositoryPort;

	@BeforeEach
	void setUp() {
		productJpaRepository.deleteAll();
		redissonClient.getKeys().deleteByPattern(DETAIL_CACHE_PREFIX + "PROD-CA-*");
		redissonClient.getKeys().deleteByPattern(DETAIL_LOCK_PREFIX + "PROD-CA-*");
		redissonClient.getKeys().deleteByPattern(INVENTORY_PREFIX + "PROD-CA-*");
		redissonClient.getKeys().deleteByPattern("user:purchased:PROD-CA-*");
		redissonClient.getKeys().deleteByPattern("ratelimit:api:purchase:USER-CA-*");
		clearInvocations(productRepositoryPort);
	}

	/**
	 * <p><b>Feature:</b> 旁路緩存（Cache-Aside）與防雪崩隨機 TTL</p>
	 * <p><b>Scenario 1:</b> 首次查詢回源並寫入隨機 TTL 快取，二次查詢直接命中快取</p>
	 * <ul>
	 *   <li><b>Given</b> H2 已存在商品 PROD-CA-001（初始庫存 50 已預熱），且靜態詳情快取為空</li>
	 *   <li><b>When</b> 連續呼叫 {@code GetProductUseCase} 查詢 PROD-CA-001 兩次</li>
	 *   <li><b>Then</b> 兩次皆回傳正確商品與即時庫存 50，底層 DB 僅被查詢 1 次，且快取 TTL 落在 600~780 秒區間</li>
	 * </ul>
	 */
	@Test
	void givenProductInDbAndEmptyCache_whenGetProductTwice_thenDbQueriedOnceAndCachedWithJitterTtl() {
		// Given
		String productId = "PROD-CA-001";
		createProductUseCase.create(new CreateProductCommand(
				productId, "Apple Watch Ultra 2", "鈦金屬限量版", new BigDecimal("27900.00"), 50L));
		clearInvocations(productRepositoryPort);

		// When
		ProductGottenResult first = getProductUseCase.getProduct(new GetProductQuery(productId));
		ProductGottenResult second = getProductUseCase.getProduct(new GetProductQuery(productId));

		// Then
		assertEquals("Apple Watch Ultra 2", first.name());
		assertEquals(50L, first.availableStock());
		assertFalse(first.soldOut());
		assertEquals(first.name(), second.name());
		assertEquals(50L, second.availableStock());

		verify(productRepositoryPort, times(1)).findByProductId(ProductId.of(productId));

		RBucket<ProductCacheSnapshot> bucket = redissonClient.getBucket(DETAIL_CACHE_PREFIX + productId);
		assertTrue(bucket.isExists(), "靜態商品快取應該存在於 Redis");
		long ttlSeconds = bucket.remainTimeToLive() / 1000L;
		assertTrue(ttlSeconds >= 595L && ttlSeconds <= 780L,
				"TTL 應落在防雪崩隨機區間 (600~780s)，實際剩餘: " + ttlSeconds + "s");
	}

	/**
	 * <p><b>Feature:</b> 防快取穿透（空值哨兵快取）</p>
	 * <p><b>Scenario 2:</b> 連續查詢不存在的商品 ID，僅首次穿透 DB，後續皆由空值哨兵攔截</p>
	 * <ul>
	 *   <li><b>Given</b> 資料庫與 Redis 皆不存在商品 PROD-CA-NOT-EXIST</li>
	 *   <li><b>When</b> 連續查詢 PROD-CA-NOT-EXIST 5 次（含 HTTP 404 端點驗證）</li>
	 *   <li><b>Then</b> 5 次皆拋出 {@code ProductNotFoundException}，DB 僅查詢 1 次，且 Redis 存有短 TTL（<= 60s）空值哨兵</li>
	 * </ul>
	 */
	@Test
	void givenNonExistentProduct_whenQueried5Times_thenDbHitOnceAndNullSentinelCached() throws Exception {
		// Given
		String missingId = "PROD-CA-NOT-EXIST";
		clearInvocations(productRepositoryPort);

		// When & Then
		for (int i = 0; i < 4; i++) {
			assertThrows(ProductNotFoundException.class,
					() -> getProductUseCase.getProduct(new GetProductQuery(missingId)));
		}
		mockMvc.perform(get("/api/v1/products/{productId}", missingId))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.status").value(404))
				.andExpect(jsonPath("$.error").value("Not Found"));

		verify(productRepositoryPort, times(1)).findByProductId(ProductId.of(missingId));

		RBucket<ProductCacheSnapshot> bucket = redissonClient.getBucket(DETAIL_CACHE_PREFIX + missingId);
		assertTrue(bucket.isExists(), "防穿透空值哨兵應存在於 Redis");
		ProductCacheSnapshot sentinel = bucket.get();
		assertNotNull(sentinel);
		assertTrue(sentinel.missing(), "快取內容應標記為 missing = true");
		long ttlSeconds = bucket.remainTimeToLive() / 1000L;
		assertTrue(ttlSeconds > 0 && ttlSeconds <= 60L, "空值哨兵 TTL 應 <= 60 秒，實際: " + ttlSeconds + "s");
	}

	/**
	 * <p><b>Feature:</b> 空值哨兵於建立商品後即時失效</p>
	 * <p><b>Scenario 3:</b> 曾被查無資料寫入空值哨兵的商品 ID，一旦建立新商品應立即清除空值並預熱庫存</p>
	 * <ul>
	 *   <li><b>Given</b> 先查詢不存在的商品 PROD-CA-NEW-01，使 Redis 寫入空值哨兵</li>
	 *   <li><b>When</b> 呼叫 {@code CreateProductUseCase} 建立 PROD-CA-NEW-01（初始庫存 20）並立即查詢</li>
	 *   <li><b>Then</b> 立即成功查回新建商品與即時庫存 20，且重複建立同 ID 應拋出 {@code ProductAlreadyExistsException}</li>
	 * </ul>
	 */
	@Test
	void givenNullSentinelCached_whenCreateProduct_thenSentinelClearedAndStockWarmedUp() {
		// Given
		String productId = "PROD-CA-NEW-01";
		assertThrows(ProductNotFoundException.class,
				() -> getProductUseCase.getProduct(new GetProductQuery(productId)));
		assertTrue(redissonClient.getBucket(DETAIL_CACHE_PREFIX + productId).isExists());

		// When
		createProductUseCase.create(new CreateProductCommand(
				productId, "新品耳機", "主動降噪", new BigDecimal("7490.00"), 20L));
		ProductGottenResult result = getProductUseCase.getProduct(new GetProductQuery(productId));

		// Then
		assertEquals("新品耳機", result.name());
		assertEquals(20L, result.availableStock());
		assertFalse(result.soldOut());

		assertThrows(ProductAlreadyExistsException.class, () -> createProductUseCase.create(
				new CreateProductCommand(productId, "重複商品", "", new BigDecimal("100"), 1L)));
	}

	/**
	 * <p><b>Feature:</b> 防快取擊穿（Mutex 雙重檢查鎖 DCL）</p>
	 * <p><b>Scenario 4:</b> 熱門商品快取過期瞬間湧入 50 併發查詢，僅放行 1 個執行緒回源 DB</p>
	 * <ul>
	 *   <li><b>Given</b> 熱門商品 PROD-CA-HOT-01 存在於資料庫，但 Redis 靜態快取剛過期被刪除</li>
	 *   <li><b>When</b> 透過 {@code CountDownLatch} 啟動 50 個執行緒於同一瞬間查詢 PROD-CA-HOT-01</li>
	 *   <li><b>Then</b> 50 個執行緒皆成功取得正確商品資料，且底層 DB 精準僅被查詢 1 次</li>
	 * </ul>
	 */
	@Test
	void givenExpiredHotProductCache_when50ConcurrentReads_thenDbQueriedExactlyOnce() throws Exception {
		// Given
		String hotProductId = "PROD-CA-HOT-01";
		createProductUseCase.create(new CreateProductCommand(
				hotProductId, "秒殺顯卡 RTX", "限量爆款", new BigDecimal("49990.00"), 100L));
		redissonClient.getBucket(DETAIL_CACHE_PREFIX + hotProductId).delete();
		clearInvocations(productRepositoryPort);

		int threadCount = 50;
		ExecutorService executor = Executors.newFixedThreadPool(threadCount);
		CountDownLatch readyLatch = new CountDownLatch(threadCount);
		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch doneLatch = new CountDownLatch(threadCount);
		AtomicInteger successCount = new AtomicInteger(0);

		// When
		for (int i = 0; i < threadCount; i++) {
			executor.submit(() -> {
				try {
					readyLatch.countDown();
					startLatch.await();

					ProductGottenResult res = getProductUseCase.getProduct(new GetProductQuery(hotProductId));
					if ("秒殺顯卡 RTX".equals(res.name()) && res.availableStock() == 100L) {
						successCount.incrementAndGet();
					}
				} catch (Exception e) {
					log.error("併發查詢發生異常", e);
				} finally {
					doneLatch.countDown();
				}
			});
		}

		readyLatch.await();
		startLatch.countDown();
		doneLatch.await();
		executor.shutdown();

		// Then
		assertEquals(threadCount, successCount.get(), "50 個併發查詢應全數成功");
		verify(productRepositoryPort, times(1)).findByProductId(ProductId.of(hotProductId));
	}

	/**
	 * <p><b>Feature:</b> 旁路緩存更新淘汰與動靜分離隔離</p>
	 * <p><b>Scenario 5:</b> 更新商品靜態資訊後僅淘汰靜態快取，絕不干擾進行中的秒殺即時庫存</p>
	 * <ul>
	 *   <li><b>Given</b> 商品 PROD-CA-UPD-01 原價 1000、初始庫存 10，已載入靜態快取且秒殺已消耗 3 件（剩餘 7 件）</li>
	 *   <li><b>When</b> 呼叫 {@code UpdateProductUseCase} 將售價修改為 899</li>
	 *   <li><b>Then</b> 靜態快取被淘汰並於下次查詢載入新價格 899，且動態即時庫存精準維持 7 件</li>
	 * </ul>
	 */
	@Test
	void givenCachedProductWithConsumedStock_whenUpdateStaticDetails_thenCacheInvalidatedAndStockPreserved() {
		// Given
		String productId = "PROD-CA-UPD-01";
		createProductUseCase.create(new CreateProductCommand(
				productId, "限量鍵盤", "機械軸", new BigDecimal("1000.00"), 10L));
		// 預熱靜態快取
		getProductUseCase.getProduct(new GetProductQuery(productId));
		assertTrue(redissonClient.getBucket(DETAIL_CACHE_PREFIX + productId).isExists());

		// 模擬 3 位使用者搶購成功消耗 3 件庫存
		for (int i = 1; i <= 3; i++) {
			String msg = purchaseLimitedItemUseCase.purchase("USER-CA-UPD-" + i, productId);
			assertTrue(msg.contains("搶購成功"));
		}

		// When
		updateProductUseCase.update(new UpdateProductCommand(
				productId, "限量鍵盤 Pro", "升級熱插拔", new BigDecimal("899.00"), ProductStatus.ACTIVE));

		// Then: 交易提交後靜態快取應已被刪除
		assertFalse(redissonClient.getBucket(DETAIL_CACHE_PREFIX + productId).isExists(),
				"更新靜態資訊後應刪除靜態快取");

		ProductGottenResult reloaded = getProductUseCase.getProduct(new GetProductQuery(productId));
		assertEquals("限量鍵盤 Pro", reloaded.name());
		assertEquals(0, new BigDecimal("899.00").compareTo(reloaded.price()));
		assertEquals(7L, reloaded.availableStock(), "更新靜態資訊絕不可覆寫或重置秒殺即時庫存");
	}

	/**
	 * <p><b>Feature:</b> 動靜分離核心驗證（秒殺扣減不使靜態快取失效 + 負數庫存歸零）</p>
	 * <p><b>Scenario 6:</b> 秒殺搶購將庫存扣至負數時，查詢商品詳情不回源 DB 且即時庫存安全顯示為 0</p>
	 * <ul>
	 *   <li><b>Given</b> 商品 PROD-CA-FLASH-01 初始庫存 3 件，已首次查詢並載入靜態快取</li>
	 *   <li><b>When</b> 5 位不同使用者依序搶購（3 人成功、2 人售完，Redis 計數器扣至 -2），再透過 API 查詢商品詳情與純庫存端點</li>
	 *   <li><b>Then</b> 全程靜態快取完全命中（DB 查詢次數維持 0），且 {@code availableStock = 0}、{@code soldOut = true}</li>
	 * </ul>
	 */
	@Test
	void givenStaticCacheLoaded_whenFlashSaleDepletesStock_thenStaticCacheRemainsValidAndStockClampedToZero()
			throws Exception {
		// Given
		String productId = "PROD-CA-FLASH-01";
		createProductUseCase.create(new CreateProductCommand(
				productId, "限量公仔", "全球 3 隻", new BigDecimal("5000.00"), 3L));
		getProductUseCase.getProduct(new GetProductQuery(productId));
		clearInvocations(productRepositoryPort);

		// When: 5 人搶 3 件 -> Redis RAtomicLong 扣到 -2
		int success = 0;
		int soldOut = 0;
		for (int i = 1; i <= 5; i++) {
			String msg = purchaseLimitedItemUseCase.purchase("USER-CA-FLASH-" + i, productId);
			if (msg.contains("搶購成功")) {
				success++;
			} else if (msg.contains("已售完")) {
				soldOut++;
			}
		}
		assertEquals(3, success);
		assertEquals(2, soldOut);

		// Then: 查詢詳情與純庫存端點，均應回傳 availableStock = 0, soldOut = true，且完全不打 DB
		mockMvc.perform(get("/api/v1/products/{productId}", productId))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.productId").value(productId))
				.andExpect(jsonPath("$.availableStock").value(0))
				.andExpect(jsonPath("$.soldOut").value(true));

		mockMvc.perform(get("/api/v1/products/{productId}/stock", productId))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.availableStock").value(0))
				.andExpect(jsonPath("$.soldOut").value(true));

		verify(productRepositoryPort, times(0)).findByProductId(any());
	}

	/**
	 * <p><b>Feature:</b> 顯式預熱／補貨重置庫存 API 與完整 REST CRUD 整合</p>
	 * <p><b>Scenario 7:</b> 售完商品透過顯式預熱補貨後即時庫存更新為 30，並驗證 REST 建立與更新端點</p>
	 * <ul>
	 *   <li><b>Given</b> 透過 {@code POST /api/v1/products} 建立商品 PROD-CA-REST-01（初始庫存 0）</li>
	 *   <li><b>When</b> 呼叫 {@code POST /api/v1/products/{id}/stock/warmup} 補貨為 30，再呼叫 {@code PUT} 更新名稱</li>
	 *   <li><b>Then</b> 庫存端點立即回傳 {@code availableStock = 30, soldOut = false}，更新端點回傳新名稱並保留 30 庫存</li>
	 * </ul>
	 */
	@Test
	void givenSoldOutProductViaRest_whenWarmupAndUpdate_thenStockRefilledAndRestEndpointsSucceed() throws Exception {
		// Given
		String productId = "PROD-CA-REST-01";
		CreateProductResource createReq = new CreateProductResource(
				productId, "初版商品", "測試描述", new BigDecimal("1999.00"), 0L);

		mockMvc.perform(post("/api/v1/products")
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(createReq)))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.productId").value(productId))
				.andExpect(jsonPath("$.availableStock").value(0))
				.andExpect(jsonPath("$.soldOut").value(true));

		// When: 顯式預熱補貨為 30
		WarmupProductStockResource warmupReq = new WarmupProductStockResource(30L);
		mockMvc.perform(post("/api/v1/products/{productId}/stock/warmup", productId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(warmupReq)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.availableStock").value(30))
				.andExpect(jsonPath("$.soldOut").value(false));

		// 再次確認純動態庫存 UseCase
		ProductStockGottenResult stockResult = getProductStockUseCase
				.getProductStock(new GetProductStockQuery(productId));
		assertEquals(30L, stockResult.availableStock());
		assertFalse(stockResult.soldOut());

		// When: PUT 更新靜態資訊
		UpdateProductResource updateReq = new UpdateProductResource(
				"改版商品", "更新後描述", new BigDecimal("2499.00"), ProductStatus.ACTIVE);
		mockMvc.perform(put("/api/v1/products/{productId}", productId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(updateReq)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.name").value("改版商品"))
				.andExpect(jsonPath("$.availableStock").value(30));

		// 驗證不帶 stock 參數的預熱（沿用資料庫既有 initialStock = 30）
		ProductStockGottenResult defaultWarmup = warmupProductStockUseCase
				.warmup(new WarmupProductStockCommand(productId, null));
		assertEquals(30L, defaultWarmup.availableStock());
	}
}
