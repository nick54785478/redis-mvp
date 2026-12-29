# 限流、防連點與分散式鎖測試文件

本文件獨立規範 `redis-mvp` 的**流量防護與併發互斥機制**測試情境，涵蓋 AOP 令牌桶限流（`@FlashSaleRateLimit`）、使用者級分散式鎖防連點、已購買防重標記以及 Watchdog 長任務自動續期。

---

## 1. 受測組件與防護規則

| 防護層 | 實作類別 | Redis Key / 參數規則 |
| :--- | :--- | :--- |
| **AOP 宣告式限流** | `RateLimitAspect` + `RateLimiterAdapter`（`RRateLimiter`） | `ratelimit:api:purchase:{userId}`，預設 **1 次 / 1 秒**（TTL 5 秒），超限回傳 `429 Too Many Requests` |
| **分散式鎖防連點** | `DistributedLockerAdapter`（`RLock`） | `lock:purchase:{userId}`，等待 `2 秒`、持有租約 `5 秒`（`executeWithLock`） |
| **Watchdog 自動續期** | `DistributedLockerAdapter.executeWithWatchdog` | `leaseTime = -1`，預設 30 秒租約、每 10 秒自動續期，適合耗時不可預估任務 |
| **已購買防重標記** | `FlashSaleApplicationService` + `CacheStateManagerAdapter` | `user:purchased:{productId}:{userId}` = `true`（TTL `24 小時`） |

---

## 2. 測試案例（Request Data 與預期結果）

### RL-01：1 秒內快速連點觸發 AOP 限流（Fast Fail 429）
- **前置條件**：`inventory:PROD-APPLE-WATCH = 10`，清除 `USER-RL-001` 之已購買與限流鍵。
- **操作**：在 1 秒內針對同一 `userId` 連續發送 2 次 `POST /api/v1/flash-sales/purchase`。
- **Request Data**：
  ```json
  {
    "userId": "USER-RL-001",
    "productId": "PROD-APPLE-WATCH"
  }
  ```
- **預期結果**：
  - **第 1 次**：`HTTP 200 OK`，`{"message": "搶購成功！系統處理中，請稍後至訂單中心查看付款資訊。"}`
  - **第 2 次**：`HTTP 429 Too Many Requests`：
    ```json
    {
      "status": 429,
      "error": "Too Many Requests",
      "message": "系統目前擁擠，請稍後再試！",
      "timestamp": "<UTC ISO-8601>"
    }
    ```

### RL-02：限流視窗過後重複購買攔截（24 小時防重）
- **前置條件**：已完成 RL-01，並**等待超過 1.2 秒**讓令牌桶補充新令牌。
- **操作**：再次以相同 `USER-RL-001` 與 `PROD-APPLE-WATCH` 發起搶購。
- **預期結果**：
  - 請求通過 AOP 限流，但於分散式鎖內被 `user:purchased:PROD-APPLE-WATCH:USER-RL-001` 攔截。
  - **HTTP Status**：`200 OK`
  - **Response Body**：`{"message": "您已經搶購過此商品，無法重複購買！"}`
  - **Redis 驗證**：`inventory:PROD-APPLE-WATCH` 不會被額外扣減。

### RL-03：單一黃牛 50 併發連點壓測
- **前置條件**：`inventory:PROD-CONCUR-SINGLE = 100`，清除 `USER-HACKER-001` 相關鍵。
- **Request Data（同毫秒併發 50 次）**：
  ```json
  {
    "userId": "USER-HACKER-001",
    "productId": "PROD-CONCUR-SINGLE"
  }
  ```
- **預期結果**：
  - 50 筆回應中：**精準 1 筆成功（`200 OK`）**，其餘 49 筆遭 `429 Too Many Requests` 或防重攔截。
  - Redis `GET inventory:PROD-CONCUR-SINGLE` 精準等於 **`99`**。
  - MySQL `flash_sale_orders` 僅落庫 **1 筆**。

### RL-04：Token Bucket 降級 Fallback 與非阻塞限流單元驗證
- **測試對象**：`RateLimiterPort`（`setupGlobalRateLimit`、`tryAcquire`、`executeIfAllowed`）。
- **預期結果**：
  - 令牌充足時放行執行核心邏輯；令牌耗盡時立即觸發 `fallback` 降級回傳，不阻塞執行緒。
  - 等待時間窗口重置後可再次取得新令牌。

### RL-05：分散式鎖互斥性與 Watchdog 長任務自動續期驗證
- **測試對象**：`DistributedLockerPort`（`executeWithLock`、`executeWithWatchdog`）。
- **操作**：
  1. 雙執行緒搶同一把鎖：Thread A 持有鎖執行 40 秒耗時任務（超過預設 30 秒租約），Thread B 嘗試獲取同一把鎖。
- **預期結果**：
  - Watchdog 每 10 秒自動為 Thread A 續期，任務超過 30 秒仍**不會提前丟鎖**；
  - Thread B 在等待逾時後被拒絕，確保臨界區絕對互斥；
  - Thread A 結束後於 `finally` 嚴格檢查 `isHeldByCurrentThread()` 並安全釋放鎖。

---

## 3. 執行方式

```powershell
# 1. 執行限流與分散式鎖（含 Watchdog）JUnit 整合測試
.\mvnw.cmd test "-Dtest=TokenBucketRateLimiterTest,DistributedLockerTest"

# 2. 執行 API 層限流、防重與 50 併發防連點測試
.\doc\testing\scripts\run-flash-sale-tests.ps1
```
