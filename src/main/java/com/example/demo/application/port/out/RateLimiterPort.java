package com.example.demo.application.port.out;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * <b>[Application Port] 分散式限流器接口</b>
 * <p>
 * 定義業務層所需的限流行為，用於保護系統資源避免被高併發流量擊垮。
 * 採用 Token Bucket (令牌桶) 概念設計，允許一定程度的突發流量。
 * </p>
 */
public interface RateLimiterPort {

    /**
     * 初始化或設定全域限流規則 (Global Rate Limit)
     * <p>例如：設定為 permits=10, interval=1, unit=SECONDS，代表全叢集每秒最多 10 個請求。</p>
     *
     * @param key      限流資源的唯一鍵值 (如 API 路徑或 UserID)
     * @param permits  在指定時間區間內，允許的最大請求數量 (令牌桶容量)
     * @param interval 時間區間長度
     * @param unit     時間區間單位
     */
    void setupGlobalRateLimit(String key, long permits, long interval, TimeUnit unit);

    /**
     * 嘗試獲取 1 個令牌 (非阻塞)
     * 
     * @param key 限流資源的唯一鍵值
     * @return true 代表獲取成功並放行；false 代表桶內無令牌，應拒絕請求
     */
    boolean tryAcquire(String key);

    /**
     * 嘗試獲取指定數量的令牌，並允許等待一段時間
     * 
     * @param key      限流資源的唯一鍵值
     * @param permits  本次需要消耗的令牌數量
     * @param timeout  最大等待時間
     * @param unit     等待時間的單位
     * @return true 代表在時間內獲取成功；false 代表逾時仍未獲取足夠令牌
     */
    boolean tryAcquire(String key, int permits, long timeout, TimeUnit unit);

    /**
     * <b>[高階封裝] 在限流保護下執行具有回傳值的業務邏輯</b>
     * 
     * @param <T>      回傳值的型別
     * @param key      限流資源的唯一鍵值
     * @param task     若未被限流，要正常執行的核心業務邏輯
     * @param fallback 若觸發限流，要執行的降級邏輯 (例如回傳快取資料或預設值)
     * @return 業務或降級邏輯的回傳結果
     */
    <T> T executeIfAllowed(String key, Supplier<T> task, Supplier<T> fallback);

    /**
     * <b>[高階封裝] 在限流保護下執行無回傳值的業務邏輯</b>
     * 
     * @param key      限流資源的唯一鍵值
     * @param task     正常執行的邏輯
     * @param fallback 觸發限流時的降級邏輯
     */
    void runIfAllowed(String key, Runnable task, Runnable fallback);
}