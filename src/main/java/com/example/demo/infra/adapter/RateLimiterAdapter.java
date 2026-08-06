package com.example.demo.infra.adapter;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.redisson.api.RRateLimiter;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.RateLimiterPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Infrastructure Adapter] Redis 分散式限流實作 (基於 Token Bucket)</b>
 * 
 * <pre>
 * 本類別為 {@link RateLimiterPort} 的具體實作。
 * 透過 Redisson 的 {@link RRateLimiter} 機制，保證在高併發叢集下的限流計算具備絕對原子性。
 * </pre>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class RateLimiterAdapter implements RateLimiterPort {

	private final RedissonClient redissonClient;

	@Override
	public void setupGlobalRateLimit(String key, long permits, long interval, TimeUnit unit) {
		RRateLimiter limiter = redissonClient.getRateLimiter(key);

		// 將傳入的 TimeUnit 與數值，轉換為標準的 java.time.Duration
		Duration rateInterval = Duration.ofMillis(unit.toMillis(interval));

		// 使用新版非 Deprecated API：trySetRate(RateType, long, Duration)
		limiter.trySetRate(RateType.OVERALL, permits, rateInterval);

		// 設定過期時間 (使用新版的 expireAsync(Duration))
		// 幫它設定 5 倍的存活時間，時間一過自動回收，避免 Redis 累積過多無用的 User Key
		limiter.expireAsync(rateInterval.multipliedBy(5));
	}

	@Override
	public boolean tryAcquire(String key) {
		RRateLimiter rateLimiter = redissonClient.getRateLimiter(key);
		// tryAcquire(1) 依然是標準用法，不阻塞直接返回
		return rateLimiter.tryAcquire(1);
	}

	@Override
	public boolean tryAcquire(String key, int permits, long timeout, TimeUnit unit) {
		RRateLimiter rateLimiter = redissonClient.getRateLimiter(key);
		try {
			// 【現代化 API】: 使用 Duration 替代 timeout + TimeUnit
			Duration timeoutDuration = Duration.ofMillis(unit.toMillis(timeout));

			// 使用新版接受 Duration 的 tryAcquire
			return rateLimiter.tryAcquire(permits, timeoutDuration);

		} catch (Exception e) {
			log.error("等待獲取令牌時發生異常 [{}]", key, e);
			return false;
		}
	}

	@Override
	public <T> T executeIfAllowed(String key, Supplier<T> task, Supplier<T> fallback) {
		if (tryAcquire(key)) {
			log.debug("限流放行 [{}]，執行核心業務邏輯", key);
			return task.get();
		} else {
			log.warn("觸發限流 [{}]，請求已被攔截，執行降級邏輯", key);
			return fallback.get();
		}
	}

	@Override
	public void runIfAllowed(String key, Runnable task, Runnable fallback) {
		executeIfAllowed(key, () -> {
			task.run();
			return null;
		}, () -> {
			fallback.run();
			return null;
		});
	}
}