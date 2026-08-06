package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.demo.application.port.out.DistributedLockerPort;

import lombok.extern.slf4j.Slf4j;

/**
 * 看門狗測試
 */
@Slf4j
@SpringBootTest
class DistributedLockerTest {

	@Autowired
	private DistributedLockerPort distributedLocker;

	@Autowired
	private RedissonClient redissonClient; // 用來輔助觀察 TTL 的變化

	@Test
	void testWatchdogRenewalMechanism() throws InterruptedException {
		String testLockKey = "test:watchdog:resource:1001";
		CountDownLatch testCompletionLatch = new CountDownLatch(1);
		AtomicBoolean threadBFailed = new AtomicBoolean(false);

		// ==========================================
		// 執行緒 A：模擬耗時任務 (啟動看門狗)
		// ==========================================
		Thread threadA = new Thread(() -> {
			log.info("[Thread A] 準備獲取鎖...");
			try {
				// 使用看門狗方法，最大等待 5 秒
				distributedLocker.runWithWatchdog(testLockKey, 5, TimeUnit.SECONDS, () -> {
					log.info("[Thread A] 成功獲取鎖，開始執行耗時任務 (預計 40 秒)...");

					try {
						// 模擬長達 40 秒的業務邏輯
						// 看門狗預設 30 秒過期，每 10 秒會自動續期
						for (int i = 0; i < 4; i++) {
							// 觀察當前鎖的剩餘時間
							RLock lock = redissonClient.getLock(testLockKey);
							long remainTimeToLive = lock.remainTimeToLive();
							log.info("[Thread A] 執行中... (第 {}0 秒)，當前鎖剩餘 TTL: {} 毫秒", i, remainTimeToLive);
							Thread.sleep(10000);
						}
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
					log.info("[Thread A] 耗時任務執行完畢，準備釋放鎖。");
				});
			} finally {
				testCompletionLatch.countDown();
			}
		});

		// ==========================================
		// 執行緒 B：模擬競爭對手
		// ==========================================
		Thread threadB = new Thread(() -> {
			try {
				// 晚 5 秒啟動，確保 Thread A 已經拿到鎖
				Thread.sleep(5000);
				log.info("[Thread B] 準備爭搶鎖...");

				// 嘗試獲取鎖，最多等 5 秒
				distributedLocker.runWithWatchdog(testLockKey, 5, TimeUnit.SECONDS, () -> {
					log.error("[Thread B] 錯誤！我不應該拿到這把鎖！看門狗機制失效了！");
				});
			} catch (RuntimeException e) {
				// 這是預期內的結果，因為 Thread A 還拿著鎖
				log.info("[Thread B] 預期內的例外發生：無法獲取鎖，因為被 Thread A 佔用了。 ({})", e.getMessage());
				threadBFailed.set(true);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});

		// 啟動兩個執行緒
		threadA.start();
		threadB.start();

		// 等待 Thread A 完全結束
		testCompletionLatch.await();

		// ==========================================
		// 斷言與驗證結果
		// ==========================================
		// 1. Thread B 應該要拋出異常而失敗，證明看門狗有效，鎖沒有因為超時而被搶走
		assertTrue(threadBFailed.get(), "Thread B 應該要獲取鎖失敗，這代表看門狗有效。");

		// 2. 驗證鎖是否被安全地徹底釋放
		RLock lock = redissonClient.getLock(testLockKey);
		assertFalse(lock.isLocked(), "測試結束，鎖應該要被安全釋放了。");
		log.info("測試通過，看門狗機制運作正常，且資源鎖已安全清除！");
	}
}