# 高併發壓力測試文件：電商秒殺 10,000 人搶 100 件

本文件為 `redis-mvp` 專案之**獨立高併發壓力測試規格與操作指南**，驗證系統在萬人同時搶購百件限量商品的極端流量下，是否能精準防止超賣、維持穩定吞吐與延遲，並完成全部訂單之非同步 MySQL 落庫。

---

## 1. 壓測目標與架構瓶頸分析

### 1.1 驗證目標
1. **絕對防超賣（正確性）**：10,000 位獨立使用者搶購 100 件商品，成功人數必須**精準等於 100**、售完攔截**精準等於 9,900**、系統錯誤為 **0**。
2. **吞吐與延遲基準（效能）**：記錄系統在受控併發度下的 **TPS（req/s）** 與 **Avg / P50 / P95 / P99 / Max 延遲**。
3. **非同步削峰與落庫一致性**：驗證 Redis Stream（`stream:outbound:orders`）無事件遺失，背景 Consumer（`order-service-group`）能將 100 筆訂單完整寫入 MySQL `flash_sale_orders`。
4. **動靜分離保護**：壓測後查詢 `GET /api/v1/products/{productId}`，`availableStock` 必須安全歸零（`0`）且 `soldOut = true`，靜態快取未因高頻扣庫存而失效。

### 1.2 實務壓測注意事項
- **併發控制（避免壓測端先崩潰）**：切勿直接開啟 10,000 條 OS Thread。本專案採用：
  - JUnit 端：Java 21+ **Virtual Threads** + `Semaphore(200)`
  - PowerShell HTTP 端：編譯式 C# `HttpClient` + `SemaphoreSlim(200)`，並主動調高 `.NET Framework 4.8` 的 `ServicePointManager.DefaultConnectionLimit`（預設僅 2 條連線，若不調高會嚴重誤測吞吐量）。
- **Tomcat 執行緒池基準**：內嵌 Tomcat 預設 `threads.max = 200`、`accept-count = 100`，故預設壓測併發度對齊 `200`。
- **Consumer Group 隔離**：執行 JUnit 壓測前，請先停止本機額外運行的開發伺服器，避免兩個實例共用同一個 Redis Consumer Group 分食 Stream 事件。

---

## 2. 壓測資料與 Request 規格

### 2.1 壓測前置初始化（建立商品 + 自動預熱）
- **Endpoint**：`POST /api/v1/products`
- **Request Data**：
  ```json
  {
    "productId": "PROD-10K-{timestamp}",
    "name": "萬人秒殺限定商品",
    "description": "10000 搶 100 壓力測試",
    "price": 19990.00,
    "initialStock": 100
  }
  ```
- 接著呼叫 `GET /api/v1/products/PROD-10K-{timestamp}` 預熱靜態商品詳情快取。

### 2.2 秒殺搶購壓測 Request（重複 10,000 位獨立使用者 `i = 0..9999`）
- **Endpoint**：`POST /api/v1/flash-sales/purchase`
- **Request Data**：
  ```json
  {
    "userId": "USER-10K-PROD-10K-{timestamp}-{i}",
    "productId": "PROD-10K-{timestamp}"
  }
  ```

---

## 3. 預期驗收標準（Acceptance Criteria）

| 檢查項目 | 預期標準 | 驗證方式 |
| :--- | :--- | :--- |
| **成功搶購筆數** | 精準 `100` 筆（`HTTP 200` 且含 `搶購成功`） | 腳本／JUnit 自動斷言 |
| **商品售完筆數** | 精準 `9,900` 筆（`HTTP 200` 且含 `已售完`） | 腳本／JUnit 自動斷言 |
| **HTTP 錯誤 / 異常數** | `0` | 腳本／JUnit 自動斷言 |
| **壓測後動靜查詢** | `availableStock = 0`、`soldOut = true` | `GET /api/v1/products/{productId}` |
| **MySQL 非同步落庫總數** | 精準 `100` 筆（無重複、無漏單） | JUnit 自動輪詢斷言 / MySQL SQL |

### MySQL 落庫驗證 SQL
```sql
-- 1. 驗證總落庫筆數精準等於 100
SELECT COUNT(*) AS persisted_orders
FROM redis_flash_sale.flash_sale_orders
WHERE product_id = 'PROD-10K-{timestamp}';

-- 2. 驗證無任何同一使用者重複建單
SELECT user_id, COUNT(*) AS cnt
FROM redis_flash_sale.flash_sale_orders
WHERE product_id = 'PROD-10K-{timestamp}'
GROUP BY user_id
HAVING COUNT(*) > 1;
```

---

## 4. 雙模式執行方式

### 模式 A：PowerShell 真實 HTTP 壓測（經完整 Tomcat REST 鏈路）
- **腳本路徑**：[stress-test-10k-flash-sale.ps1](scripts/stress-test-10k-flash-sale.ps1)
- **指令**：
  ```powershell
  # 預設參數：10,000 人搶 100 件，最大併發度 200
  .\doc\testing\scripts\stress-test-10k-flash-sale.ps1

  # 自訂目標位址、人數、庫存與併發度
  .\doc\testing\scripts\stress-test-10k-flash-sale.ps1 `
      -BaseUrl "http://localhost:8080" `
      -TotalUsers 10000 `
      -Stock 100 `
      -MaxConcurrency 200
  ```

### 模式 B：JUnit Virtual Threads 壓測（含 MySQL 自動輪詢斷言與 Redis 鍵清理）
- **測試類別**：`com.example.demo.FlashSaleStressIntegrationTest`（標註 `@Tag("stress")`，日常 `mvn test` 預設排除）
- **指令**：
  ```powershell
  .\mvnw.cmd test -Pstress "-Dtest=FlashSaleStressIntegrationTest"
  ```

---

## 5. 基準實測數據（Baseline — 2026-12-29）

單機實測環境（Temurin Java 22.0.2 + Spring Boot 4.1.0 + Redisson 4.3.0 + MySQL 8.0.40 + Redis 同機運行，併發度 200）：

| 壓測指標 | 模式 B（JUnit Virtual Threads） | 模式 A（PowerShell 真實 HTTP） |
| :--- | :---: | :---: |
| **總請求數** | `10,000` | `10,000` |
| **搶購成功 / 售完 / 異常** | **`100` / `9,900` / `0`** | **`100` / `9,900` / `0`** |
| **總耗時** | `10,747 ms` | `11,518 ms` |
| **吞吐量（TPS）** | **`930.5 req/s`** | **`868.2 req/s`** |
| **延遲 Avg / P50 / P95 / P99 / Max** | `141.6 / 138 / 299 / 383 / 592 ms` | `228.1 / 225 / 351 / 426 / 565 ms` |
| **MySQL 落庫驗證** | `100` 筆 PASS | 精準落庫 `redis_flash_sale` |

---

## 6. 進階調校方向（若需挑戰 5,000+ TPS）

1. **Redis Lua Script 原子化**：將「防重檢查 + 庫存扣減 + 寫入已購標記 + `XADD` 發佈」合併為單一 Lua Script，將單筆請求的 Redis 往返（RTT）從 6~7 次降至 1~2 次。
2. **Tomcat 與 Redisson 連線池擴容**：視壓測機 CPU 核心數調高 `server.tomcat.threads.max`（如 `400`）與 Redisson `connectionPoolSize`。
3. **跨機壓測隔離**：將壓測發射端（k6 / JMeter）移至獨立機器，避免壓測客戶端與 App／Redis／MySQL 搶佔同一台機器的 CPU 與網路緩衝區。
