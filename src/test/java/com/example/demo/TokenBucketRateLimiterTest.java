package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.demo.application.port.out.RateLimiterPort;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@SpringBootTest
class TokenBucketRateLimiterTest {

    @Autowired
    private RateLimiterPort rateLimiter;

    @Autowired
    private RedissonClient redissonClient;

    private final String TEST_KEY_1 = "test:ratelimit:api:burst";
    private final String TEST_KEY_2 = "test:ratelimit:api:fallback";

    @BeforeEach
	void setUp() {
		// 正確的清理方式：直接對 RRateLimiter 物件呼叫 delete()
		// 這樣 Redisson 才會自動把該限流器底層關聯的所有隱藏 Key (如 {key}:value) 全部徹底清除
		redissonClient.getRateLimiter(TEST_KEY_1).delete();
		redissonClient.getRateLimiter(TEST_KEY_2).delete();
	}
    
    // ===================================================================================
    // tryAcquire 核心限流測試群組
    // ===================================================================================

    /**
     * 測試令牌桶的突發流量 (Burst) 處理能力。
     *
     * <p><b>Scenario:</b> 當瞬間流量超過令牌桶容量時，攔截多餘的請求
     * <ul>
     * <li><b>Given</b> 設定每 2 秒產生 3 個令牌的全域限流規則</li>
     * <li><b>When</b> 瞬間發起 4 次獲取令牌的請求</li>
     * <li><b>Then</b> 前 3 次請求必須成功放行，第 4 次請求必須被限流攔截 (回傳 false)</li>
     * </ul>
     */
    @Test
    void givenRateLimitRule_whenRequestsExceedCapacity_thenRejectExcessRequests() {
        // Given
        rateLimiter.setupGlobalRateLimit(TEST_KEY_1, 3, 2, TimeUnit.SECONDS);

        // When & Then
        assertTrue(rateLimiter.tryAcquire(TEST_KEY_1), "第 1 次請求應該成功");
        assertTrue(rateLimiter.tryAcquire(TEST_KEY_1), "第 2 次請求應該成功");
        assertTrue(rateLimiter.tryAcquire(TEST_KEY_1), "第 3 次請求應該成功");
        assertFalse(rateLimiter.tryAcquire(TEST_KEY_1), "第 4 次請求應該被限流攔截");
    }

    /**
     * 測試令牌桶的自動補充 (Refill) 機制。
     *
     * <p><b>Scenario:</b> 當令牌耗盡後，經過指定時間區間應自動補充令牌
     * <ul>
     * <li><b>Given</b> 設定每 2 秒產生 3 個令牌的限流規則，並且已經將初始令牌耗盡</li>
     * <li><b>When</b> 系統等待 2.5 秒 (超過一個補充週期)</li>
     * <li><b>Then</b> 令牌桶應被重新填滿，後續的 3 次請求必須成功，第 4 次被攔截</li>
     * </ul>
     */
    @Test
    void givenDepletedBucket_whenWaitForRefillInterval_thenTokensAreReplenished() throws InterruptedException {
        // Given
        rateLimiter.setupGlobalRateLimit(TEST_KEY_1, 3, 2, TimeUnit.SECONDS);
        rateLimiter.tryAcquire(TEST_KEY_1);
        rateLimiter.tryAcquire(TEST_KEY_1);
        rateLimiter.tryAcquire(TEST_KEY_1); // 耗盡初始令牌

        // When
        Thread.sleep(2500);

        // Then
        assertTrue(rateLimiter.tryAcquire(TEST_KEY_1), "補充後，第 1 次請求應該成功");
        assertTrue(rateLimiter.tryAcquire(TEST_KEY_1), "補充後，第 2 次請求應該成功");
        assertTrue(rateLimiter.tryAcquire(TEST_KEY_1), "補充後，第 3 次請求應該成功");
        assertFalse(rateLimiter.tryAcquire(TEST_KEY_1), "桶再次耗盡，第 4 次請求應該被攔截");
    }

    // ===================================================================================
    // executeIfAllowed 降級邏輯測試群組
    // ===================================================================================

    /**
     * 測試高階封裝方法在未被限流時的行為。
     *
     * <p><b>Scenario:</b> 當令牌充足時，應執行核心邏輯並略過降級邏輯
     * <ul>
     * <li><b>Given</b> 設定一組限流規則，且目前有足夠的令牌可供使用</li>
     * <li><b>When</b> 呼叫 executeIfAllowed 嘗試執行業務邏輯</li>
     * <li><b>Then</b> 應該成功回傳核心邏輯的結果，且降級邏輯 (Fallback) 不會被觸發</li>
     * </ul>
     */
    @Test
    void givenTokensAvailable_whenExecuteIfAllowed_thenExecutesMainTask() {
        // Given
        rateLimiter.setupGlobalRateLimit(TEST_KEY_2, 1, 10, TimeUnit.SECONDS);
        AtomicInteger successCounter = new AtomicInteger(0);
        AtomicInteger fallbackCounter = new AtomicInteger(0);

        // When
        String result = rateLimiter.executeIfAllowed(TEST_KEY_2,
                () -> {
                    successCounter.incrementAndGet();
                    return "Success_Data";
                },
                () -> {
                    fallbackCounter.incrementAndGet();
                    return "Fallback_Data";
                }
        );

        // Then
        assertEquals("Success_Data", result, "應該回傳核心邏輯的結果");
        assertEquals(1, successCounter.get(), "核心邏輯應該被執行 1 次");
        assertEquals(0, fallbackCounter.get(), "降級邏輯不應該被執行");
    }

    /**
     * 測試高階封裝方法在觸發限流時的降級行為。
     *
     * <p><b>Scenario:</b> 當令牌耗盡時，應攔截核心邏輯並啟動降級保護機制
     * <ul>
     * <li><b>Given</b> 設定一組限流規則，並預先將可用令牌耗盡</li>
     * <li><b>When</b> 呼叫 executeIfAllowed 嘗試執行業務邏輯</li>
     * <li><b>Then</b> 核心邏輯不應被執行，且應該回傳降級邏輯 (Fallback) 的結果</li>
     * </ul>
     */
    @Test
    void givenTokensDepleted_whenExecuteIfAllowed_thenExecutesFallbackTask() {
        // Given
        rateLimiter.setupGlobalRateLimit(TEST_KEY_2, 1, 10, TimeUnit.SECONDS);
        rateLimiter.tryAcquire(TEST_KEY_2); // 預先耗盡僅有的 1 個令牌

        AtomicInteger successCounter = new AtomicInteger(0);
        AtomicInteger fallbackCounter = new AtomicInteger(0);

        // When
        String result = rateLimiter.executeIfAllowed(TEST_KEY_2,
                () -> {
                    successCounter.incrementAndGet();
                    return "Success_Data";
                },
                () -> {
                    fallbackCounter.incrementAndGet();
                    return "Fallback_Data";
                }
        );

        // Then
        assertEquals("Fallback_Data", result, "被限流時，應該回傳 Fallback 邏輯的結果");
        assertEquals(0, successCounter.get(), "核心邏輯不應該被執行");
        assertEquals(1, fallbackCounter.get(), "降級邏輯應該被執行 1 次");
    }
}