package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.example.demo.application.port.out.CacheStateManagerPort;
import com.example.demo.iface.dto.PurchaseRequest;
import com.example.demo.infra.persistence.order.repository.OrderJpaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Integration Test] 秒殺系統高併發壓力測試與 H2 資料驗證</b>
 * <p>
 * 本測試套件模擬真實上線時的極端流量情境，驗證分散式架構下的限流、防連點、防超賣與非同步落庫機制。
 * </p>
 */
@Slf4j
@SpringBootTest
@AutoConfigureMockMvc
class FlashSaleConcurrencyIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private CacheStateManagerPort cacheStateManager;

	@Autowired
	private OrderJpaRepository orderJpaRepository;

	private static final String PRODUCT_ID = "PROD-APPLE-WATCH";
	private static final String INVENTORY_KEY = "inventory:" + PRODUCT_ID;

	/**
	 * <b>情境一：防連點與限流測試 (單一使用者並發 50 次請求)</b>
	 * <p>
	 * <h3>Gherkin Scenario:</h3>
	 * <ul>
	 *   <li><b>Given</b> 系統中某秒殺商品的庫存充足 (設定為 100 件)，且清除該使用者的歷史購買與限流狀態</li>
	 *   <li><b>When</b> 單一黃牛使用者在同一毫秒透過外掛連續發出 50 次搶購請求</li>
	 *   <li><b>Then</b> AOP 限流與分散式鎖機制成功生效，該使用者最終只能成功搶購 1 次，其餘請求全數被攔截</li>
	 * </ul>
	 * </p>
	 */
	@Test
	void givenSingleUser_whenConcurrent50Requests_thenOnlyOneShouldSucceed() throws Exception {
		// Given: 準備充足庫存 100 件，並清除該使用者先前的購買標記
		cacheStateManager.initAtomicLong(INVENTORY_KEY, 100);
		String userId = "USER-HACKER-001";
		cacheStateManager.deleteKey("user:purchased:" + PRODUCT_ID + ":" + userId);

		PurchaseRequest requestDto = new PurchaseRequest(userId, PRODUCT_ID);
		String requestJson = objectMapper.writeValueAsString(requestDto);

		int concurrentRequests = 50;
		ExecutorService executor = Executors.newFixedThreadPool(concurrentRequests);
		CountDownLatch readyLatch = new CountDownLatch(concurrentRequests);
		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch doneLatch = new CountDownLatch(concurrentRequests);

		AtomicInteger successCount = new AtomicInteger(0);
		AtomicInteger tooManyRequestsCount = new AtomicInteger(0);

		// When: 模擬瞬間 50 個執行緒同時發動攻擊
		for (int i = 0; i < concurrentRequests; i++) {
			executor.submit(() -> {
				try {
					readyLatch.countDown();
					startLatch.await();

					MvcResult result = mockMvc.perform(post("/api/v1/flash-sales/purchase")
							.contentType(MediaType.APPLICATION_JSON).content(requestJson)).andReturn();

					int status = result.getResponse().getStatus();
					String responseBody = result.getResponse().getContentAsString();

					if (status == 200 && responseBody.contains("搶購成功")) {
						successCount.incrementAndGet();
					} else if (status == 429) {
						tooManyRequestsCount.incrementAndGet();
					}
				} catch (Exception e) {
					log.error("請求發生異常", e);
				} finally {
					doneLatch.countDown();
				}
			});
		}

		readyLatch.await();
		startLatch.countDown(); // 鳴槍起跑
		doneLatch.await();

		// Then: 驗證防連點機制是否完美運作
		assertEquals(1, successCount.get(), "防連點機制失效，黃牛成功購買了多次！");

		executor.shutdown();
		Thread.sleep(2000);
	}

	/**
	 * <b>情境二：防超賣與非同步落庫驗證 (100 個不同使用者，搶 10 件庫存)</b>
	 * <p>
	 * <h3>Gherkin Scenario:</h3>
	 * <ul>
	 *   <li><b>Given</b> 系統中某秒殺商品的庫存僅剩 10 件，且 100 個不同的消費者已就緒</li>
	 *   <li><b>When</b> 100 個不同的使用者在同一瞬間按下搶購按鈕</li>
	 *   <li><b>Then</b> Redis 原子扣減成功防止超賣，精準只有 10 人搶購成功；且背景 Consumer 順利將訂單非同步寫入 H2 資料庫，筆數相符</li>
	 * </ul>
	 * </p>
	 */
	@Test
	void given100Users_whenOnly10Inventory_thenExactly10ShouldSucceed() throws Exception {
		// Given: 準備庫存精準只有 10 件
		int inventory = 10;
		cacheStateManager.initAtomicLong(INVENTORY_KEY, inventory);

		int totalUsers = 100;
		ExecutorService executor = Executors.newFixedThreadPool(totalUsers);
		CountDownLatch readyLatch = new CountDownLatch(totalUsers);
		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch doneLatch = new CountDownLatch(totalUsers);

		AtomicInteger successCount = new AtomicInteger(0);
		AtomicInteger soldOutCount = new AtomicInteger(0);

		// When: 100 個不同使用者同時發動搶購
		for (int i = 0; i < totalUsers; i++) {
			String userId = "USER-NORMAL-" + i;
			cacheStateManager.deleteKey("user:purchased:" + PRODUCT_ID + ":" + userId);

			PurchaseRequest requestDto = new PurchaseRequest(userId, PRODUCT_ID);
			String requestJson = objectMapper.writeValueAsString(requestDto);

			executor.submit(() -> {
				try {
					readyLatch.countDown();
					startLatch.await();

					MvcResult result = mockMvc.perform(post("/api/v1/flash-sales/purchase")
							.contentType(MediaType.APPLICATION_JSON).content(requestJson)).andReturn();

					String responseBody = result.getResponse().getContentAsString();

					if (responseBody.contains("搶購成功")) {
						successCount.incrementAndGet();
					} else if (responseBody.contains("已售完")) {
						soldOutCount.incrementAndGet();
					}
				} catch (Exception e) {
					log.error("請求發生異常", e);
				} finally {
					doneLatch.countDown();
				}
			});
		}

		readyLatch.await();
		startLatch.countDown(); // 鳴槍起跑
		doneLatch.await();

		// Then Part 1: 驗證是否發生超賣，成功人數必須等於庫存
		assertEquals(inventory, successCount.get(), "發生超賣嚴重 Bug！系統賣出了比庫存更多的商品！");

		executor.shutdown();

		// 給背景 Consumer 2 秒鐘的時間將 Redis Stream 的事件非同步寫入 H2 資料庫
		Thread.sleep(2000);

		// Then Part 2: 從 H2 資料庫撈出資料進行落地驗證
		long dbOrderCount = orderJpaRepository.count();
		log.info("📊 H2 資料庫中實際落庫的訂單總筆數: {}", dbOrderCount);

		assertEquals(10, dbOrderCount, "非同步落庫的訂單數量與搶購成功人數不符！");

		orderJpaRepository.findAll().forEach(order -> log.info("✔️ H2 訂單驗證 - 業務單號: [{}], 使用者: [{}], 商品: [{}], 狀態: [{}]",
				order.getOrderId(), order.getUserId(), order.getProductId(), order.getStatus()));
	}
}