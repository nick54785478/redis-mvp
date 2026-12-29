# 動靜分離與快取一致性測試文件

本文件獨立規範 `Product`（靜態主檔）與 `FlashSale`（動態即時庫存）之間的**動靜分離邊界**與**交易提交後快取淘汰一致性**測試案例。

---

## 1. 動靜分離四大測試鐵律

1. **秒殺高頻扣減絕不淘汰靜態快取**：`inventory:{id}` 的 `DECR` 操作不得觸發 `cache:product:detail:{id}` 失效。
2. **更新靜態資訊絕不覆寫進行中庫存**：`PUT /api/v1/products/{id}` 僅於交易提交後刪除 `cache:product:detail:{id}`，絕不動 `inventory:{id}`。
3. **負數庫存顯示安全歸零**：秒殺賣光後 `RAtomicLong` 可能為負值，對外查詢一律正規化為 `Math.max(0L, rawStock)` 並標記 `soldOut = true`。
4. **讀路徑絕不自動回填初始庫存**：若 `inventory:{id}` 遺失，查詢僅安全回傳 `0` 並記錄 `WARN`，必須由建立或顯式 `warmup` API 初始化（防止售完商品滿血復活超賣）。

---

## 2. 測試案例（Request Data 與預期結果）

### SD-01：秒殺扣減至負數時，靜態快取保持命中且庫存顯示安全歸零
- **前置條件**：
  1. `POST /api/v1/products` 建立 `PROD-SD-FLASH`（`initialStock = 3`）。
  2. `GET /api/v1/products/PROD-SD-FLASH` 載入靜態快取。
- **操作**：
  1. 依序以 5 個不同使用者呼叫 `POST /api/v1/flash-sales/purchase`（`PROD-SD-FLASH`）→ 3 成功、2 售完（Redis 計數器扣至 `-2`）。
  2. 呼叫 `GET /api/v1/products/PROD-SD-FLASH` 與 `GET /api/v1/products/PROD-SD-FLASH/stock`。
- **預期結果**：
  - 兩支 API 皆回傳 `HTTP 200 OK`，且 `availableStock = 0`、`soldOut = true`（不暴露負數）。
  - `cache:product:detail:PROD-SD-FLASH` 依然存在（未遭淘汰），全程未對 MySQL 發起額外 `SELECT`。

### SD-02：更新靜態商品資訊（`afterCommit` 刪靜態快取，保留即時庫存）
- **前置條件**：
  1. 建立 `PROD-SD-UPD`（原價 `1000.00`、`initialStock = 10`）並載入靜態快取。
  2. 執行 3 次秒殺搶購（即時庫存消耗至 `7`）。
- **操作**：呼叫 `PUT /api/v1/products/PROD-SD-UPD`：
  ```json
  {
    "name": "限量鍵盤 Pro",
    "description": "升級熱插拔軸體",
    "price": 899.00,
    "status": "ACTIVE"
  }
  ```
- **預期結果**：
  - `HTTP 200 OK`，提交後 `cache:product:detail:PROD-SD-UPD` 立即被刪除。
  - 再次 `GET /api/v1/products/PROD-SD-UPD` 回傳新名稱 `限量鍵盤 Pro`、新價格 `899.00`，且 `availableStock` 精準維持 **`7`**。

### SD-03：顯式預熱與補貨重置庫存
- **前置條件**：承接 SD-01 已售完商品 `PROD-SD-FLASH`（`availableStock = 0`）。
- **操作**：呼叫 `POST /api/v1/products/PROD-SD-FLASH/stock/warmup`：
  ```json
  {
    "stock": 30
  }
  ```
- **預期結果**：
  - `HTTP 200 OK`：`{"productId": "PROD-SD-FLASH", "availableStock": 30, "soldOut": false}`。
  - 若省略 Request Body（`stock = null`），則依資料庫既有的 `initialStock` 重新預熱 Redis。

### SD-04：讀路徑庫存鍵遺失防超賣保護（不自動回填 `initialStock`）
- **前置條件**：商品 `PROD-SD-NOKEY` 已存在於 MySQL（`initialStock = 50`），手動刪除 Redis 動態鍵 `DEL inventory:PROD-SD-NOKEY`。
- **操作**：呼叫 `GET /api/v1/products/PROD-SD-NOKEY/stock`。
- **預期結果**：
  - 回傳 `HTTP 200 OK`，`availableStock = 0`、`soldOut = true`，Server Log 記錄 `WARN`。
  - Redis 中 `inventory:PROD-SD-NOKEY` 仍維持不存在（未被讀路徑偷填回 `50`）。

---

## 3. 執行方式

```powershell
# JUnit 整合測試（Scenario 5、6、7）
.\mvnw.cmd test "-Dtest=ProductCacheAsideIntegrationTest"

# API 腳本測試（PTC-06、PTC-07、PTC-08）
.\doc\testing\scripts\run-product-cache-aside-tests.ps1
```
