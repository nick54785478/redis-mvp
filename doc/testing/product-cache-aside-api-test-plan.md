# Product 動靜分離與旁路緩存 API 測試文件

本文件針對 `ProductController`（`/api/v1/products`）以及與 `FlashSaleController`（`/api/v1/flash-sales/purchase`）串聯的**動靜分離**情境，提供完整的 Request Data、預期結果、Redis／MySQL 驗證方式與可直接執行的自動化腳本。

---

## 1. 測試目標與 API 規格總覽

| Endpoint | Method | 用途 | 正常狀態碼 |
| :--- | :---: | :--- | :---: |
| `/api/v1/products` | `POST` | 建立商品主檔、清除空值哨兵、自動預熱 Redis 初始庫存 | `201 Created` |
| `/api/v1/products/{productId}` | `GET` | 動靜組裝查詢（靜態 Cache-Aside + DCL + 空值哨兵 + 動態庫存） | `200 OK` |
| `/api/v1/products/{productId}` | `PUT` | 更新商品靜態資訊（Commit 後僅刪靜態快取，不動即時庫存） | `200 OK` |
| `/api/v1/products/{productId}/stock` | `GET` | 純動態即時庫存查詢（動靜分離獨立端點） | `200 OK` |
| `/api/v1/products/{productId}/stock/warmup` | `POST` | 顯式預熱／補貨重置 Redis 即時庫存 | `200 OK` |

### 關鍵 Redis Key 對照

| Key 格式 | 動／靜分類 | 預期行為 |
| :--- | :---: | :--- |
| `cache:product:detail:{productId}` | 靜態 | 有效商品 TTL 為 `600 ~ 780 秒`（防雪崩）；查無商品空值哨兵 TTL `<= 60 秒`（防穿透） |
| `lock:cache:product:detail:{productId}` | 鎖 | 防擊穿雙重檢查鎖（等待 3 秒、租約 5 秒，執行完畢立即釋放） |
| `inventory:{productId}` | 動態 | 即時庫存 `RAtomicLong`，由建立／預熱設定、由秒殺扣減；讀路徑絕不自動重置 |

---

## 2. 前置準備

1. 確認本機 Redis 已啟動（預設 `localhost:6379`，密碼 `0935`）。
2. 重新啟動 Spring Boot 應用程式以載入最新 `Product` 模組：
   ```powershell
   .\mvnw.cmd spring-boot:run
   ```
3. MySQL 連線資訊（啟動時自動建庫）：
   - Host / Port：`localhost:3306`
   - Database：`redis_flash_sale`（測試環境使用獨立庫 `redis_flash_sale_test`）
   - Username / Password：`root` / `root`

---

## 3. 測試案例（Request Data 與預期結果）

### PTC-01：建立商品、自動預熱庫存與重複建立衝突檢查

#### PTC-01a：首次建立商品
- **Endpoint**：`POST /api/v1/products`
- **Request Data**：
  ```json
  {
    "productId": "PROD-API-001",
    "name": "Apple Watch Ultra 2",
    "description": "鈦金屬限量秒殺版",
    "price": 27900.00,
    "initialStock": 50
  }
  ```
- **預期結果**：
  - **HTTP Status**：`201 Created`
  - **Response Body**：
    ```json
    {
      "productId": "PROD-API-001",
      "name": "Apple Watch Ultra 2",
      "description": "鈦金屬限量秒殺版",
      "price": 27900.00,
      "status": "ACTIVE",
      "initialStock": 50,
      "availableStock": 50,
      "soldOut": false,
      "createdAt": "<UTC ISO-8601>"
    }
    ```
  - **Redis 狀態**：`GET inventory:PROD-API-001` → `50`
  - **MySQL 狀態**：`products` 表新增 1 筆 `product_id = 'PROD-API-001'`

#### PTC-01b：重複建立相同 `productId`
- **Endpoint**：`POST /api/v1/products`（重送與 PTC-01a 相同 Payload）
- **預期結果**：
  - **HTTP Status**：`409 Conflict`
  - **Response Body**：
    ```json
    {
      "status": 409,
      "error": "Conflict",
      "message": "商品識別碼已存在，無法重複建立: PROD-API-001",
      "timestamp": "<UTC ISO-8601>"
    }
    ```

---

### PTC-02：旁路緩存讀取與防雪崩隨機 TTL
- **Endpoint**：`GET /api/v1/products/PROD-API-001`（連續呼叫 2 次）
- **預期結果**：
  - 兩次皆回傳 **HTTP Status `200 OK`**，`name = "Apple Watch Ultra 2"`、`availableStock = 50`、`soldOut = false`。
  - **Server Console SQL Log**：僅第 1 次查詢印出 `select ... from products where product_id=?`，第 2 次完全命中快取不查 DB。
  - **Redis 狀態**：`TTL cache:product:detail:PROD-API-001` 落在 **`600 ~ 780 秒`** 區間內。

---

### PTC-03：防快取穿透（空值哨兵快取）
- **Endpoint**：`GET /api/v1/products/PROD-API-NOT-EXIST`（連續呼叫 3 次）
- **預期結果**：
  - 3 次皆回傳 **HTTP Status `404 Not Found`**：
    ```json
    {
      "status": 404,
      "error": "Not Found",
      "message": "找不到指定的商品: PROD-API-NOT-EXIST",
      "timestamp": "<UTC ISO-8601>"
    }
    ```
  - **Server Console SQL Log**：僅第 1 次查 DB，第 2、3 次由空值哨兵直接攔截。
  - **Redis 狀態**：`cache:product:detail:PROD-API-NOT-EXIST` 存在且 `TTL` 在 **`1 ~ 60 秒`** 內。

---

### PTC-04：新建商品自動清除殘留空值哨兵
- **前置條件**：已完成 PTC-03（`PROD-API-NOT-EXIST` 存在空值哨兵快取）。
- **步驟 1**：`POST /api/v1/products`
  ```json
  {
    "productId": "PROD-API-NOT-EXIST",
    "name": "新上架耳機",
    "description": "原本不存在的新商品",
    "price": 7490.00,
    "initialStock": 20
  }
  ```
- **步驟 2**：立即呼叫 `GET /api/v1/products/PROD-API-NOT-EXIST`
- **預期結果**：
  - 步驟 1 回傳 `201 Created`，自動刪除舊空值哨兵並預熱 `inventory:PROD-API-NOT-EXIST = 20`。
  - 步驟 2 立即回傳 **`200 OK`**，`name = "新上架耳機"`、`availableStock = 20`（不會被舊空值快取擋住 60 秒）。

---

### PTC-05：防快取擊穿（50 併發查詢過期熱點商品）
- **前置條件**：手動刪除 `cache:product:detail:PROD-API-001` 模擬熱點 Key 剛好過期。
- **操作**：於同一瞬間併發送出 **50 次** `GET /api/v1/products/PROD-API-001`。
- **預期結果**：
  - 50 次請求全數回傳 **`200 OK`** 且 `name = "Apple Watch Ultra 2"`。
  - **Server Console SQL Log**：透過分散式鎖雙重檢查鎖（DCL），50 併發請求中**僅觸發 1 次 `select ... from products`**。
  - **Redis 狀態**：`cache:product:detail:PROD-API-001` 成功重建（TTL `600 ~ 780 秒`）。

---

### PTC-06：動靜分離整合秒殺扣減與負數庫存安全歸零
- **前置條件**：建立限量 3 件商品 `PROD-API-FLASH`，先呼叫 1 次 `GET /api/v1/products/PROD-API-FLASH` 載入靜態快取。
- **步驟 1**：依序以 5 個不同使用者呼叫 `POST /api/v1/flash-sales/purchase`：
  ```json
  {
    "userId": "USER-API-FLASH-1",
    "productId": "PROD-API-FLASH"
  }
  ```
  （`USER-API-FLASH-1` ~ `USER-API-FLASH-5`，3 位成功、2 位售完，Redis `inventory:PROD-API-FLASH` 扣至 `-2`）
- **步驟 2**：查詢 `GET /api/v1/products/PROD-API-FLASH` 與 `GET /api/v1/products/PROD-API-FLASH/stock`。
- **預期結果**：
  - 兩支 API 皆回傳 **`200 OK`**，且 **`availableStock = 0`**、**`soldOut = true`**（不會暴露 `-2`）。
  - **Redis 狀態**：`cache:product:detail:PROD-API-FLASH` **未被刪除**（秒殺高頻扣減不干擾靜態快取，不觸發回源 DB）。

---

### PTC-07：更新靜態商品資訊（淘汰靜態快取，不干擾進行中庫存）
- **前置條件**：建立商品 `PROD-API-UPD`（原價 `1000.00`、初始庫存 `10`），載入靜態快取後執行 3 次秒殺搶購（即時庫存剩 `7`）。
- **Endpoint**：`PUT /api/v1/products/PROD-API-UPD`
- **Request Data**：
  ```json
  {
    "name": "限量鍵盤 Pro",
    "description": "升級熱插拔軸體",
    "price": 899.00,
    "status": "ACTIVE"
  }
  ```
- **預期結果**：
  - **HTTP Status**：`200 OK`，`name = "限量鍵盤 Pro"`、`price = 899.00`、`availableStock = 7`。
  - **Redis 狀態**：`PUT` 提交後 `cache:product:detail:PROD-API-UPD` 已被刪除；`inventory:PROD-API-UPD` 維持 **`7`**。
  - 再次呼叫 `GET /api/v1/products/PROD-API-UPD` 取得最新名稱／價格且 `availableStock = 7`。

---

### PTC-08：顯式預熱／補貨重置庫存
- **前置條件**：延續 PTC-06 已售完商品 `PROD-API-FLASH`（`availableStock = 0`）。
- **Endpoint**：`POST /api/v1/products/PROD-API-FLASH/stock/warmup`
- **Request Data**：
  ```json
  {
    "stock": 30
  }
  ```
- **預期結果**：
  - **HTTP Status**：`200 OK`
  - **Response Body**：
    ```json
    {
      "productId": "PROD-API-FLASH",
      "availableStock": 30,
      "soldOut": false
    }
    ```
  - 再次呼叫 `GET /api/v1/products/PROD-API-FLASH/stock` 回傳 `availableStock = 30`、`soldOut = false`。

---

### PTC-09：請求參數驗證失敗（Bean Validation）
- **Endpoint**：`POST /api/v1/products`
- **Request Data**：
  ```json
  {
    "productId": "",
    "name": "   ",
    "description": "無效資料",
    "price": -10,
    "initialStock": -5
  }
  ```
- **預期結果**：
  - **HTTP Status**：`400 Bad Request`
  - **Response Body**：`status = 400`、`error = "Validation Failed"`，`message` 包含 `商品 ID 不能為空`、`商品名稱不能為空`、`商品售價不能小於 0`、`初始庫存不能小於 0`。

---

## 4. MySQL 資料庫驗證 SQL

連線至 `localhost:3306` 的 `redis_flash_sale`（帳號／密碼：`root` / `root`）後可執行：

```sql
USE redis_flash_sale;

-- 1. 查看所有已建立的商品靜態主檔與初始庫存設定
SELECT id, product_id, name, price, status, initial_stock, created_at, updated_at
FROM products
ORDER BY id DESC;

-- 2. 對照秒殺落庫訂單數（例如驗證 PTC-06 限量 3 件只落庫 3 筆）
SELECT product_id, COUNT(*) AS order_count
FROM flash_sale_orders
GROUP BY product_id;
```

---

## 5. 執行腳本

| 腳本路徑 | 適用環境 | 說明 |
| :--- | :--- | :--- |
| `doc/testing/scripts/run-product-cache-aside-tests.ps1` | Windows PowerShell 5.1 / 7+ | 內建 RESP TCP Redis 驗證（免裝 `redis-cli`）+ 50 併發防擊穿壓測與自動斷言 |
| `doc/testing/scripts/run-product-cache-aside-tests.sh` | Git Bash / Linux / macOS | 使用 `curl` 與 `redis-cli` 執行 PTC-01 ~ PTC-09 |

### Windows PowerShell 執行方式

```powershell
# 預設連線 localhost:8080 與 localhost:6379 (密碼 0935)
.\doc\testing\scripts\run-product-cache-aside-tests.ps1

# 自訂位址或密碼
.\doc\testing\scripts\run-product-cache-aside-tests.ps1 -BaseUrl "http://localhost:8080" -RedisPassword "0935"
```

### Bash / curl 執行方式

```bash
chmod +x doc/testing/scripts/run-product-cache-aside-tests.sh
./doc/testing/scripts/run-product-cache-aside-tests.sh
```

### 執行內建 JUnit 整合測試（含 DB 回源次數 Spy 斷言）

```powershell
.\mvnw.cmd test "-Dtest=ProductDomainTest,ProductCacheAsideIntegrationTest"
```
