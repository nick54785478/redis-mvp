# 快取三大防護測試文件：防擊穿、防穿透、防雪崩

本文件獨立規範 `ProductQueryService`（旁路緩存 Cache-Aside）針對經典快取三大問題的防護測試情境、驗證指標與操作腳本。

> 相關設計文件：[product-cache-aside-design.md](../design/product-cache-aside-design.md)｜知識文件：[cache-aside-pattern.md](../knowledge/cache-aside-pattern.md)

---

## 1. 防護機制與預期 Redis 行為

| 快取問題 | 採用機制 | 關鍵配置 | 驗證重點 |
| :--- | :--- | :--- | :--- |
| **快取雪崩（Avalanche）** | 隨機過期偏移（TTL Jitter） | 基礎 `600s` + 隨機 `0 ~ 180s` | 多個商品 Key 的 TTL 分散於 `600 ~ 780s`，避免集體同時失效 |
| **快取穿透（Penetration）** | 空值哨兵快取（`ProductCacheSnapshot.missing = true`） | 短 TTL `60s` | 重複查詢不存在 ID 僅打 DB 1 次，且新建同 ID 時主動清除哨兵 |
| **快取擊穿（Breakdown）** | Mutex 分散式鎖 + 雙重檢查鎖（DCL） | `lock:cache:product:detail:{id}`（wait `3s`, lease `5s`） | 熱點 Key 過期瞬間 50 併發查詢，僅放行 **1 個執行緒**回源 DB |

---

## 2. 測試案例（Request Data 與預期結果）

### CP-01：旁路緩存命中與防雪崩隨機 TTL 驗證
- **前置條件**：建立商品 `PROD-CP-001`（`POST /api/v1/products`），此時靜態快取尚未載入。
- **操作**：連續呼叫 `GET /api/v1/products/PROD-CP-001` 兩次。
- **預期結果**：
  - 第 1 次回源 MySQL 並寫入 `cache:product:detail:PROD-CP-001`；第 2 次直接命中 Redis，不查 DB。
  - Redis `TTL cache:product:detail:PROD-CP-001` 必須落在 **`600 ~ 780 秒`** 區間。

### CP-02：防快取穿透（連續查詢不存在的商品 ID）
- **操作**：針對不存在的 `PROD-CP-NOT-EXIST` 連續呼叫 `GET /api/v1/products/PROD-CP-NOT-EXIST` 5 次。
- **預期結果**：
  - 5 次皆回傳 **`HTTP 404 Not Found`**：
    ```json
    {
      "status": 404,
      "error": "Not Found",
      "message": "找不到指定的商品: PROD-CP-NOT-EXIST",
      "timestamp": "<UTC ISO-8601>"
    }
    ```
  - MySQL 僅被查詢 **1 次**（第 2 ~ 5 次直接命中 `missing = true` 空值哨兵）。
  - Redis `TTL cache:product:detail:PROD-CP-NOT-EXIST` 落在 **`1 ~ 60 秒`**。

### CP-03：防穿透副作用消除（建立同 ID 商品即時清除空值哨兵）
- **前置條件**：剛完成 CP-02，Redis 仍存有 `PROD-CP-NOT-EXIST` 的空值哨兵。
- **操作**：
  1. `POST /api/v1/products` 建立 `productId = "PROD-CP-NOT-EXIST"`、`initialStock = 20`。
  2. 立即呼叫 `GET /api/v1/products/PROD-CP-NOT-EXIST`。
- **預期結果**：
  - 建立提交（`afterCommit`）自動執行 `DEL cache:product:detail:PROD-CP-NOT-EXIST`。
  - 立即查詢回傳 **`HTTP 200 OK`** 與 `availableStock = 20`，不需等待 60 秒哨兵過期。

### CP-04：防快取擊穿（50 併發查詢過期熱點商品 + DCL）
- **前置條件**：商品 `PROD-CP-HOT-01` 存在於 MySQL；手動刪除 `cache:product:detail:PROD-CP-HOT-01` 模擬熱點過期瞬間。
- **操作**：使用 `CountDownLatch`（JUnit）或 `Task.WaitAll`（PowerShell）在同一瞬間併發發送 **50 次** `GET /api/v1/products/PROD-CP-HOT-01`。
- **預期結果**：
  - **50 / 50** 請求全數回傳 `HTTP 200 OK` 與正確商品資訊。
  - 透過 `@MockitoSpyBean`（或 MySQL SQL Log）驗證底層 `findByProductId` **精準僅被呼叫 1 次**，其餘 49 個執行緒於取得鎖後經 Double-Check 直接命中重建後的快取。

---

## 3. Redis 狀態檢查指令

```bash
# 檢查靜態快取 TTL（有效商品 600~780s / 空值哨兵 <= 60s）
redis-cli -h localhost -p 6379 -a 0935 TTL cache:product:detail:PROD-CP-001

# 手動刪除熱點快取模擬擊穿
redis-cli -h localhost -p 6379 -a 0935 DEL cache:product:detail:PROD-CP-HOT-01
```

## 4. 執行方式

```powershell
# 1. 執行含 @MockitoSpyBean DB 回源次數精準斷言之 JUnit 整合測試
.\mvnw.cmd test "-Dtest=ProductCacheAsideIntegrationTest"

# 2. 執行 API 層自動化測試腳本（涵蓋 PTC-02 ~ PTC-05）
.\doc\testing\scripts\run-product-cache-aside-tests.ps1
```
