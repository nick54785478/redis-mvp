package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.demo.application.contract.command.CreateProductCommand;
import com.example.demo.application.contract.dto.ProductGottenResult;
import com.example.demo.application.contract.query.GetProductQuery;
import com.example.demo.application.port.in.CreateProductUseCase;
import com.example.demo.application.port.in.GetProductUseCase;
import com.example.demo.application.port.in.PurchaseLimitedItemUseCase;
import com.example.demo.infra.persistence.order.repository.OrderJpaRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Stress Test] 電商秒殺 10,000 人搶 100 件極限壓力測試</b>
 * <p>
 * 標註 {@code @Tag("stress")}，日常 {@code mvn test} 預設略過；
 * 執行方式：{@code .\mvnw.cmd test -Pstress "-Dtest=FlashSaleStressIntegrationTest"}。
 * </p>
 */
@Slf4j
@Tag("stress")
@SpringBootTest
class FlashSaleStressIntegrationTest {

	private static final int TOTAL_USERS = 10_000;
	private static final int INITIAL_STOCK = 100;
	private static final int MAX_CONCURRENCY = 200;

	@Autowired
	private CreateProductUseCase createProductUseCase;

	@Autowired
	private GetProductUseCase getProductUseCase;

	@Autowired
	private PurchaseLimitedItemUseCase purchaseLimitedItemUseCase;

	@Autowired
	private OrderJpaRepository orderJpaRepository;

	@Autowired
	private RedissonClient redissonClient;

	/**
	 * <p><b>Feature:</b> 萬人秒殺防超賣、動靜分離與非同步落庫壓測</p>
	 * <p><b>Scenario:</b> 10,000 位不同使用者併發搶購 100 件限量商品</p>
	 * <ul>
	 *   <li><b>Given</b> 透過 {@code CreateProductUseCase} 建立限量 100 件商品並預熱 Redis 庫存與靜態快取</li>
	 *   <li><b>When</b> 使用 Java 21 Virtual Threads 搭配 {@code Semaphore(200)} 併發控制，發射 10,000 名獨立使用者的搶購請求</li>
	 *   <li><b>Then</b> 精準僅 100 人成功、9,900 人售完、0 筆異常；商品查詢顯示 {@code availableStock = 0, soldOut = true}；
	 *       且 Redis Stream 背景 Consumer 將精準 100 筆訂單完整寫入 MySQL</li>
	 * </ul>
	 */
	@Test
	void given100Stock_when10000UsersPurchaseConcurrently_thenExactly100SucceedAndPersistToMysql() throws Exception {
		// Given: 建立專屬限量 100 件商品並自動預熱 Redis 庫存與靜態快取
		String productId = "PROD-STRESS-10K-" + System.currentTimeMillis();
		createProductUseCase.create(new CreateProductCommand(
				productId,
				"萬人秒殺旗艦限定組",
				"10,000 搶 100 壓力測試專用商品",
				new BigDecimal("19990.00"),
				INITIAL_STOCK));

		ProductGottenResult beforeFlashSale = getProductUseCase.getProduct(new GetProductQuery(productId));
		assertEquals(INITIAL_STOCK, beforeFlashSale.availableStock(), "壓測前即時庫存應為 100");

		Semaphore concurrencyLimiter = new Semaphore(MAX_CONCURRENCY);
		CountDownLatch doneLatch = new CountDownLatch(TOTAL_USERS);
		AtomicInteger successCount = new AtomicInteger(0);
		AtomicInteger soldOutCount = new AtomicInteger(0);
		AtomicInteger errorCount = new AtomicInteger(0);
		AtomicLongArray latenciesMs = new AtomicLongArray(TOTAL_USERS);

		long startNanos = System.nanoTime();

		// When: 使用 Java 21+ Virtual Threads 發射 10,000 筆不同使用者請求
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (int i = 0; i < TOTAL_USERS; i++) {
				final int userIndex = i;
				final String userId = "USER-STRESS-" + productId + "-" + i;

				executor.submit(() -> {
					boolean acquired = false;
					try {
						concurrencyLimiter.acquire();
						acquired = true;

						long reqStart = System.nanoTime();
						String result = purchaseLimitedItemUseCase.purchase(userId, productId);
						long elapsedMs = Duration.ofNanos(System.nanoTime() - reqStart).toMillis();
						latenciesMs.set(userIndex, elapsedMs);

						if (result.contains("搶購成功")) {
							successCount.incrementAndGet();
						} else if (result.contains("已售完")) {
							soldOutCount.incrementAndGet();
						} else {
							errorCount.incrementAndGet();
							log.warn("非預期業務回應 [{}]: {}", userId, result);
						}
					} catch (Exception e) {
						errorCount.incrementAndGet();
						log.error("搶購請求發生異常 [{}]", userId, e);
					} finally {
						if (acquired) {
							concurrencyLimiter.release();
						}
						doneLatch.countDown();
					}
				});
			}

			doneLatch.await();
		}

		long totalElapsedMs = Math.max(1L, Duration.ofNanos(System.nanoTime() - startNanos).toMillis());
		double tps = (TOTAL_USERS * 1000.0) / totalElapsedMs;

		long[] sortedLatencies = new long[TOTAL_USERS];
		long sumLatency = 0L;
		for (int i = 0; i < TOTAL_USERS; i++) {
			sortedLatencies[i] = latenciesMs.get(i);
			sumLatency += sortedLatencies[i];
		}
		Arrays.sort(sortedLatencies);
		long p50 = sortedLatencies[(int) (TOTAL_USERS * 0.50)];
		long p95 = sortedLatencies[(int) (TOTAL_USERS * 0.95)];
		long p99 = sortedLatencies[(int) (TOTAL_USERS * 0.99)];
		long max = sortedLatencies[TOTAL_USERS - 1];
		double avg = sumLatency / (double) TOTAL_USERS;

		log.info("============================================================");
		log.info("📊 10,000 搶 100 JUnit 壓測報告 (Concurrency={})", MAX_CONCURRENCY);
		log.info("   Total Requests : {}", TOTAL_USERS);
		log.info("   Success        : {} (Expected: {})", successCount.get(), INITIAL_STOCK);
		log.info("   Sold Out       : {} (Expected: {})", soldOutCount.get(), TOTAL_USERS - INITIAL_STOCK);
		log.info("   Errors         : {}", errorCount.get());
		log.info("   Total Elapsed  : {} ms | Throughput: {} req/s", totalElapsedMs, String.format("%.1f", tps));
		log.info("   Latency (ms)   : Avg={}, P50={}, P95={}, P99={}, Max={}",
				String.format("%.1f", avg), p50, p95, p99, max);
		log.info("============================================================");

		// Then Part 1: 驗證搶購結果精準不超賣
		assertEquals(INITIAL_STOCK, successCount.get(), "成功搶購人數必須精準等於 100（不可超賣或少賣）！");
		assertEquals(TOTAL_USERS - INITIAL_STOCK, soldOutCount.get(), "售完攔截數必須等於 9,900！");
		assertEquals(0, errorCount.get(), "壓測過程中不應發生系統異常！");

		// Then Part 2: 驗證動靜分離查詢結果（負數庫存已安全歸零，靜態快取未失效）
		ProductGottenResult afterFlashSale = getProductUseCase.getProduct(new GetProductQuery(productId));
		assertEquals(0L, afterFlashSale.availableStock(), "售完後對外顯示即時庫存應歸零");
		assertTrue(afterFlashSale.soldOut(), "售完旗標應為 true");

		// Then Part 3: 等待 Redis Stream Consumer 完成全部 100 筆非同步落庫至 MySQL
		long persistedCount = awaitPersistedOrderCount(productId, INITIAL_STOCK, Duration.ofSeconds(15));
		// 多等 500ms 確認無額外重複落庫
		Thread.sleep(500);
		persistedCount = orderJpaRepository.countByProductId(productId);
		log.info("📦 MySQL 實際非同步落庫筆數 [{}]: {}", productId, persistedCount);
		assertEquals(INITIAL_STOCK, persistedCount, "MySQL 非同步落庫訂單總筆數必須精準等於 100！");

		// 清理本次壓測產生的 10,000 組暫時限流與已購買 Redis Key，避免長期佔用記憶體
		redissonClient.getKeys().deleteByPattern("ratelimit:api:purchase:USER-STRESS-" + productId + "-*");
		redissonClient.getKeys().deleteByPattern("user:purchased:" + productId + ":*");
		redissonClient.getKeys().delete("inventory:" + productId, "cache:product:detail:" + productId);
	}

	private long awaitPersistedOrderCount(String productId, long expected, Duration timeout) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeout.toMillis();
		long current = 0L;
		while (System.currentTimeMillis() < deadline) {
			current = orderJpaRepository.countByProductId(productId);
			if (current >= expected) {
				return current;
			}
			Thread.sleep(250);
		}
		return current;
	}
}
