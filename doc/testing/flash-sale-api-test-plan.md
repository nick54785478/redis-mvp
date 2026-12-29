# Flash Sale API 測試文件

本文件針對 `FlashSaleController`（`POST /api/v1/flash-sales/purchase`）提供完整的功能測試、參數檢核、限流防重、防超賣高併發壓測與 MySQL 非同步落庫驗證規格，並附上可直接執行的測試腳本。

---

## 1. 測試目標與 API 規格

| 項目 | 說明 |
| :--- | :--- |
| **Controller** | `com.example.demo.iface.rest.FlashSaleController` |
| **Endpoint** | `POST /api/v1/flash-sales/purchase` |
| **Base URL (預設)** | `http://localhost:8080` |
| **Content-Type** | `application/json` |

### Request Body (`PurchaseRequest`)

```json
{
  "userId": "USER-001",
  "productId": "PROD-APPLE-WATCH"
}
```

| 欄位 | 型別 | 必填 | 驗證規則 |
| :--- | :--- | :---: | :--- |
| `userId` | `String` | 是 | `@NotBlank(message = "使用者 ID 不能為空")` |
| `productId` | `String` | 是 | `@NotBlank(message = "商品 ID 不能為空")` |

### Response Body

- **業務回應（HTTP 200，`PurchaseResponse`）**：
  ```json
  {
    "message": "搶購成功！系統處理中，請稍後至訂單中心查看付款資訊。"
  }
  ```
- **異常回應（HTTP 400 / 429 / 500，`GlobalExceptionHandler.ErrorResponse`）**：
  ```json
  {
    "status": 429,
    "error": "Too Many Requests",
    "message": "系統目前擁擠，請稍後再試！",
    "timestamp": "2026-12-28T11:35:00.000+0000"
  }
  ```

---

## 2. 測試環境與前置準備

### 2.1 確認 Redis 服務已啟動
預設連線設定位於 `src/main/resources/application.properties`：
- Host：`localhost`
- Port：`6379`
- Password：`0935`

### 2.2 啟動 Spring Boot 應用程式
```powershell
.\mvnw.cmd spring-boot:run
```

啟動後會自動連線本機 MySQL 並建立資料庫與資料表，可使用 MySQL Client / DBeaver / Workbench 觀察非同步落庫結果：
- **Host / Port**：`localhost:3306`
- **Database**：`redis_flash_sale`（測試環境使用獨立庫 `redis_flash_sale_test`）
- **Username / Password**：`root` / `root`

### 2.3 Redis 關鍵 Key 說明與初始化方式
系統內部使用的 Redis Key 命名規則如下：

| Key 格式 | 用途 | 預設規則 |
| :--- | :--- | :--- |
| `inventory:{productId}` | 商品庫存（`RAtomicLong`） | 必須以純數字字串初始化，例如 `SET inventory:PROD-APPLE-WATCH 10` |
| `user:purchased:{productId}:{userId}` | 已購買防重標記 | 購買成功後寫入 `true`，TTL 24 小時 |
| `ratelimit:api:purchase:{userId}` | AOP 令牌桶限流 | 預設 1 次 / 1 秒（過期時間 5 秒） |
| `lock:purchase:{userId}` | 使用者防連點分散式鎖 | 等待 2 秒、持有租約 5 秒 |
| `stream:outbound:orders` | 訂單非同步事件 Stream | Consumer Group：`order-service-group` |

手動初始化測試資料範例（`redis-cli`）：
```bash
redis-cli -h localhost -p 6379 -a 0935 SET inventory:PROD-APPLE-WATCH 10
redis-cli -h localhost -p 6379 -a 0935 DEL user:purchased:PROD-APPLE-WATCH:USER-001
```

---

## 3. 測試案例（Request Data 與預期結果）

### TC-01：正常搶購成功與非同步落庫驗證
- **測試目的**：驗證庫存充足且未購買過的使用者可成功搶購，並透過 Redis Stream 非同步寫入 MySQL 資料庫。
- **前置條件**：
  - `SET inventory:PROD-APPLE-WATCH 10`
  - 清除 `user:purchased:PROD-APPLE-WATCH:USER-001` 與 `ratelimit:api:purchase:USER-001`
- **Request Data**：
  ```json
  {
    "userId": "USER-001",
    "productId": "PROD-APPLE-WATCH"
  }
  ```
- **預期結果**：
  - **HTTP Status**：`200 OK`
  - **Response Body**：
    ```json
    {
      "message": "搶購成功！系統處理中，請稍後至訂單中心查看付款資訊。"
    }
    ```
  - **Redis 狀態**：
    - `GET inventory:PROD-APPLE-WATCH` → `9`
    - `EXISTS user:purchased:PROD-APPLE-WATCH:USER-001` → `1`（TTL 約 86400 秒）
    - `stream:outbound:orders` 新增 1 筆事件並由 `order-service-group` 完成 ACK
  - **MySQL 資料庫（約 1~2 秒內非同步落庫）**：
    - `flash_sale_orders` 新增 1 筆資料：`user_id = 'USER-001'`、`product_id = 'PROD-APPLE-WATCH'`、`status = 'PENDING_PAYMENT'`

---

### TC-02：同使用者重複購買攔截（防重）
- **測試目的**：驗證已搶購成功的使用者在限流視窗過後再次請求同商品，會被防重機制攔截且不扣減庫存。
- **前置條件**：
  - 已完成 TC-01（`USER-001` 已購買 `PROD-APPLE-WATCH`）
  - 等待超過 1 秒（讓 AOP 限流令牌補充完成，避免先觸發 HTTP 429）
- **Request Data**：
  ```json
  {
    "userId": "USER-001",
    "productId": "PROD-APPLE-WATCH"
  }
  ```
- **預期結果**：
  - **HTTP Status**：`200 OK`
  - **Response Body**：
    ```json
    {
      "message": "您已經搶購過此商品，無法重複購買！"
    }
    ```
  - **Redis 狀態**：`inventory:PROD-APPLE-WATCH` 維持不變（仍為 `9`）
  - **MySQL 資料庫**：不新增任何重複訂單

---

### TC-03：同使用者短時間連點觸發 AOP 限流
- **測試目的**：驗證 `@FlashSaleRateLimit`（預設 1 秒 1 次）能於業務邏輯執行前 Fast Fail，回傳 HTTP 429。
- **前置條件**：
  - `SET inventory:PROD-APPLE-WATCH 10`
  - 清除 `user:purchased:PROD-APPLE-WATCH:USER-RATE-001` 與 `ratelimit:api:purchase:USER-RATE-001`
- **操作步驟**：在 1 秒內針對相同 `userId` 連續發送 2 次相同請求。
- **Request Data**：
  ```json
  {
    "userId": "USER-RATE-001",
    "productId": "PROD-APPLE-WATCH"
  }
  ```
- **預期結果**：
  - **第 1 次請求**：
    - **HTTP Status**：`200 OK`
    - **Response Body**：
      ```json
      {
        "message": "搶購成功！系統處理中，請稍後至訂單中心查看付款資訊。"
      }
      ```
  - **第 2 次請求（1 秒內立即重送）**：
    - **HTTP Status**：`429 Too Many Requests`
    - **Response Body**：
      ```json
      {
        "status": 429,
        "error": "Too Many Requests",
        "message": "系統目前擁擠，請稍後再試！",
        "timestamp": "<UTC ISO-8601 時間>"
      }
      ```

---

### TC-04：商品已售完（庫存為 0 或未初始化）
- **測試目的**：驗證商品無庫存時原子扣減後 `< 0`，正確回傳已售完訊息，且不標記已購買、不產生訂單。
- **前置條件**：
  - `SET inventory:PROD-SOLD-OUT 0`（或該 Key 未初始化）
  - 清除 `user:purchased:PROD-SOLD-OUT:USER-002`
- **Request Data**：
  ```json
  {
    "userId": "USER-002",
    "productId": "PROD-SOLD-OUT"
  }
  ```
- **預期結果**：
  - **HTTP Status**：`200 OK`
  - **Response Body**：
    ```json
    {
      "message": "很抱歉，商品已售完！"
    }
    ```
  - **Redis 狀態**：不寫入 `user:purchased:PROD-SOLD-OUT:USER-002`
  - **MySQL 資料庫**：不新增任何訂單

---

### TC-05：請求參數驗證失敗（Bean Validation）
- **測試目的**：驗證缺少必要欄位或傳入空白字串時，由 `GlobalExceptionHandler` 攔截並回傳 HTTP 400。

#### TC-05a：`userId` 為空白
- **Request Data**：
  ```json
  {
    "userId": "",
    "productId": "PROD-APPLE-WATCH"
  }
  ```
- **預期結果**：
  - **HTTP Status**：`400 Bad Request`
  - **Response Body**：
    ```json
    {
      "status": 400,
      "error": "Validation Failed",
      "message": "userId: 使用者 ID 不能為空",
      "timestamp": "<UTC ISO-8601 時間>"
    }
    ```

#### TC-05b：`productId` 為空白
- **Request Data**：
  ```json
  {
    "userId": "USER-003",
    "productId": "   "
  }
  ```
- **預期結果**：
  - **HTTP Status**：`400 Bad Request`
  - **Response Body**：
    ```json
    {
      "status": 400,
      "error": "Validation Failed",
      "message": "productId: 商品 ID 不能為空",
      "timestamp": "<UTC ISO-8601 時間>"
    }
    ```

#### TC-05c：`userId` 與 `productId` 皆缺漏
- **Request Data**：
  ```json
  {}
  ```
- **預期結果**：
  - **HTTP Status**：`400 Bad Request`
  - **Response Body**：`status = 400`、`error = "Validation Failed"`，`message` 同時包含 `userId: 使用者 ID 不能為空` 與 `productId: 商品 ID 不能為空`（以 `; ` 分隔）。

---

### TC-06：單一使用者高併發連點壓測（防連點 + 限流）
- **測試目的**：模擬單一黃牛同時發出 50 筆併發請求，驗證最終僅允許 1 次成功。
- **前置條件**：
  - `SET inventory:PROD-CONCUR-SINGLE 100`
  - 清除 `user:purchased:PROD-CONCUR-SINGLE:USER-HACKER-001` 與 `ratelimit:api:purchase:USER-HACKER-001`
- **Request Data（同時併發 50 次）**：
  ```json
  {
    "userId": "USER-HACKER-001",
    "productId": "PROD-CONCUR-SINGLE"
  }
  ```
- **預期結果**：
  - 50 次回應中：
    - 搶購成功（HTTP 200 且含 `搶購成功`）：**精準 1 筆**
    - 其餘 49 筆：被 AOP 限流攔截（HTTP 429）或防重攔截（HTTP 200 含 `無法重複購買`）
  - **MySQL 資料庫**：`product_id = 'PROD-CONCUR-SINGLE'` 且 `user_id = 'USER-HACKER-001'` 僅有 **1 筆**訂單。

---

### TC-07：多使用者高併發搶購壓測（防超賣 + 非同步落庫）
- **測試目的**：模擬 100 位不同使用者同時搶購 10 件限量商品，驗證不超賣且非同步落庫筆數一致。
- **前置條件**：
  - `SET inventory:PROD-CONCUR-MULTI 10`
  - 清除 `user:purchased:PROD-CONCUR-MULTI:USER-NORMAL-0` ~ `USER-NORMAL-99`
- **Request Data（`i = 0..99`，同時併發 100 次）**：
  ```json
  {
    "userId": "USER-NORMAL-{i}",
    "productId": "PROD-CONCUR-MULTI"
  }
  ```
- **預期結果**：
  - 100 次回應中：
    - 搶購成功（HTTP 200 且含 `搶購成功`）：**精準 10 筆**
    - 商品已售完（HTTP 200 且含 `已售完`）：**精準 90 筆**
  - **MySQL 資料庫（等待約 2 秒後查詢）**：
    - `SELECT COUNT(*) FROM flash_sale_orders WHERE product_id = 'PROD-CONCUR-MULTI'` → **10**

---

## 4. MySQL 資料庫驗證 SQL

連線至 `localhost:3306` 的 `redis_flash_sale`（帳號／密碼：`root` / `root`），執行以下 SQL 驗證非同步落庫結果：

```sql
USE redis_flash_sale;

-- 1. 查看所有已落庫的秒殺訂單
SELECT id, order_id, BIN_TO_UUID(source_event_id) AS source_event_id, user_id, product_id, status, created_at
FROM flash_sale_orders
ORDER BY id DESC;

-- 2. 依商品統計落庫總筆數（驗證防超賣）
SELECT product_id, COUNT(*) AS order_count
FROM flash_sale_orders
GROUP BY product_id;

-- 3. 檢查單一商品內是否有同一使用者重複建單（預期應無任何資料）
SELECT product_id, user_id, COUNT(*) AS cnt
FROM flash_sale_orders
GROUP BY product_id, user_id
HAVING COUNT(*) > 1;
```

---

## 5. 執行腳本

本目錄下提供兩份可直接執行的 API 測試腳本（涵蓋 TC-01 ~ TC-07）：

| 腳本路徑 | 適用環境 | 說明 |
| :--- | :--- | :--- |
| `doc/testing/scripts/run-flash-sale-tests.ps1` | Windows PowerShell 5.1 / 7+ | 內建 `.NET HttpClient` 非同步併發壓測、自動驗證回應與摘要報告 |
| `doc/testing/scripts/run-flash-sale-tests.sh` | Git Bash / Linux / macOS | 使用 `curl` 執行功能與併發測試 |

### 5.1 Windows PowerShell 執行方式

```powershell
# 使用預設參數（localhost:8080，自動透過 redis-cli 初始化庫存）
.\doc\testing\scripts\run-flash-sale-tests.ps1

# 自訂 API 位址或 Redis 密碼
.\doc\testing\scripts\run-flash-sale-tests.ps1 -BaseUrl "http://localhost:8080" -RedisPassword "0935"

# 若 Redis 跑在 Docker 容器中，可指定容器名稱
.\doc\testing\scripts\run-flash-sale-tests.ps1 -RedisDockerContainer "redis"

# 若已手動初始化 Redis 庫存，可跳過自動 Redis 初始化步驟
.\doc\testing\scripts\run-flash-sale-tests.ps1 -SkipRedisInit
```

### 5.2 Bash / curl 執行方式

```bash
chmod +x doc/testing/scripts/run-flash-sale-tests.sh
./doc/testing/scripts/run-flash-sale-tests.sh
```

### 5.3 執行內建 JUnit 高併發整合測試（含自動 MySQL 落庫筆數斷言）

```powershell
.\mvnw.cmd test -Dtest=FlashSaleConcurrencyIntegrationTest
```

---

## 6. 10,000 人搶 100 件極限壓力測試（Stress Testing）

> 完整壓測規格、瓶頸分析、驗收指標與實測 Baseline 請參閱獨立專題文件：[stress-testing-10k-flash-sale.md](stress-testing-10k-flash-sale.md)。

針對大型電商萬人搶購情境，提供兩套獨立壓測方案（預設不納入日常 `mvnw test` 避免拖慢建置）：

### 6.1 PowerShell 真實 HTTP 壓測腳本
- **腳本路徑**：`doc/testing/scripts/stress-test-10k-flash-sale.ps1`
- **特性**：內建編譯式 C# `HttpClient` + `SemaphoreSlim` 非同步壓測引擎，自動建立限量 100 件商品並預熱庫存，輸出 **TPS、Avg / P50 / P95 / P99 / Max 延遲**與防超賣驗證結果。
- **執行方式**：
  ```powershell
  .\doc\testing\scripts\stress-test-10k-flash-sale.ps1

  # 自訂總人數、庫存與最大併發度
  .\doc\testing\scripts\stress-test-10k-flash-sale.ps1 -TotalUsers 10000 -Stock 100 -MaxConcurrency 200
  ```

### 6.2 JUnit Virtual Threads 壓測類別（`@Tag("stress")`）
- **測試類別**：`com.example.demo.FlashSaleStressIntegrationTest`
- **特性**：以 Java 21+ Virtual Threads + `Semaphore(200)` 執行 10,000 搶 100，並自動驗證 MySQL `flash_sale_orders` 精準非同步落庫 100 筆與動靜分離查詢結果。
- **執行方式**：
  ```powershell
  .\mvnw.cmd test -Pstress "-Dtest=FlashSaleStressIntegrationTest"
  ```
