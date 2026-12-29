# Redis Stream 三層重試、PEL 補償與死信佇列（DLQ）測試文件

本文件針對 `FlashSaleOrderConsumer` 與 `OrderStreamProperties` 所實作的三層可靠消費架構（**BL-01 啟動恢復**、**BL-02 跨實例逾時搶佔**、**BL-03 最大重試上限與死信佇列 DLQ**），提供完整測試案例、注入資料（Payload）、預期結果與可直接執行的自動化腳本。

> 相關設計文件：[redis-stream-recovery-dlq-design.md](../design/redis-stream-recovery-dlq-design.md)｜知識文件：[redis-stream-event-publishing.md](../knowledge/redis-stream-event-publishing.md)

---

## 1. 測試環境與前置準備

### 1.1 兩種驗證方式
| 驗證模式 | 需要 MySQL / Redis | 適用時機 |
| :--- | :---: | :--- |
| **純單元測試（`unit`）** | 否 | 開發過程秒級驗證三層補償邏輯與邊界條件 |
| **實機整合測試（`integration`）** | 是 | CI／本機完整驗證 Redis PEL、`XCLAIM`、DLQ 與 MySQL 落庫（採獨立測試 Stream Key，不干擾主 Stream） |
| **活體注入實測（`live`）** | 是（且需啟動應用） | 直接對運行中的 Spring Boot 實例注入模擬當機 Pending 與毒藥訊息，親眼觀察補償排程與 DLQ 運作 |

### 1.2 活體實測快速參數啟動建議
預設 `claim-min-idle-time = 30s`、`claim-interval = 15s`、`max-retries = 3`。若想在 **15 秒內**觀察完整重試與進入死信佇列，建議用覆寫參數啟動應用：

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--app.stream.order.claim-min-idle-time=3s --app.stream.order.claim-interval=2s --app.stream.order.max-retries=2"
```

---

## 2. 測試案例（測試資料與預期結果）

### RDLQ-01（BL-01）：固定 Consumer 名稱與啟動恢復（`0-0`）
- **測試目的**：驗證實例擁有穩定可預測的 `consumerName`，重啟時能先拉取自身上次當機前未 ACK 的 Pending 訊息並完成落庫與 `XACK`。
- **前置條件**：
  - 群組 `order-service-group` 已建立。
  - 固定消費者名稱（如 `test-fixed-consumer-01` 或預設 `watch-dog-module-{HOSTNAME}`）。
- **注入事件資料（Stream `XADD`）**：
  ```json
  {
    "eventId": "11111111-1111-1111-1111-111111111111",
    "eventType": "FlashSaleOrderCreated",
    "tenantId": "TENANT-DEFAULT",
    "occurredAt": "2026-12-29T12:00:00Z",
    "userId": "USER-BL01",
    "productId": "PROD-BL01"
  }
  ```
- **操作步驟**：
  1. 以同一 `consumerName` 執行 `XREADGROUP ... >` 讀取該事件，但**刻意不發 `XACK`**（模擬崩潰殘留於 PEL）。
  2. 重啟實例（或呼叫 `consumer.recoverOwnPendingMessages()`）。
- **預期結果**：
  - 啟動恢復掃描 `0-0` 立即處理該筆 Pending 訊息（不須等待 `claimMinIdleTime`）。
  - **MySQL 狀態**：`flash_sale_orders` 新增 1 筆 `source_event_id = 11111111-...`、`user_id = 'USER-BL01'`、`status = 'PENDING_PAYMENT'`。
  - **Redis PEL 狀態**：`XPENDING <stream> <group>` 總數歸零（`0`）。

---

### RDLQ-02（BL-02）：跨實例逾時搶佔重試（`XPENDING` + `XCLAIM`）
- **測試目的**：驗證某實例永久下線後，其未 ACK 訊息在未逾時前不被誤搶，超過 `claimMinIdleTime` 後由存活實例搶佔重試並落庫。
- **注入事件資料（Stream `XADD`）**：
  ```json
  {
    "eventId": "22222222-2222-2222-2222-222222222222",
    "eventType": "FlashSaleOrderCreated",
    "tenantId": "TENANT-DEFAULT",
    "occurredAt": "2026-12-29T12:00:00Z",
    "userId": "USER-BL02",
    "productId": "PROD-BL02"
  }
  ```
- **操作步驟**：
  1. 模擬已下線實例 `dead-instance-99` 呼叫 `XREADGROUP ... >` 讀取該事件但不發 `XACK`。
  2. 逾時門檻到達前檢查：存活實例不應提前搶佔。
  3. 等待超過 `claimMinIdleTime`，等待背景排程（或手動呼叫 `reclaimTimedOutPendingMessages()`）。
- **預期結果**：
  - 存活實例印出 `🔄 [BL-02 逾時搶佔重試]` 日誌，完成 `XCLAIM` 與落庫。
  - **MySQL 狀態**：`flash_sale_orders` 新增 1 筆 `user_id = 'USER-BL02'` 訂單。
  - **Redis PEL 狀態**：`XPENDING` 歸零（`0`）。

---

### RDLQ-03（BL-02 + 冪等性）：DB 已提交但 ACK 前當機（幽靈處理防重）
- **測試目的**：驗證「訂單已寫入 MySQL、但發送 `XACK` 前當機」情境下，跨實例搶佔重試不會產生重複訂單，且能正常清除 PEL。
- **注入事件資料**：同上格式，`eventId = 33333333-3333-3333-3333-333333333333`、`userId = "USER-IDEM"`、`productId = "PROD-IDEM"`。
- **操作步驟**：
  1. 先將該事件透過 `CreateOrderUseCase.process(event)` 寫入 MySQL（模擬已 Commit）。
  2. 讓模擬崩潰實例 `crashed-after-commit` 讀取 Stream 訊息但不發 `XACK`。
  3. 等待超過 `claimMinIdleTime` 觸發逾時搶佔重試。
- **預期結果**：
  - `OrderApplicationService` 檢出 `existsBySourceEventId == true`，印出重複事件 `WARN` 後正常返回，外層順利發出 `XACK`。
  - **MySQL 狀態**：`COUNT(*) WHERE product_id = 'PROD-IDEM'` 精準維持 **`1`**（無重複建單）。
  - **Redis PEL 狀態**：歸零（`0`）。

---

### RDLQ-04（BL-03）：毒藥訊息超過最大重試次數轉發死信佇列（DLQ）
- **測試目的**：驗證永久無法解析／缺少必填欄位的毒藥訊息在重試超過 `maxRetries` 後，自動寫入 `stream:dlq:orders` 並對原 Stream 發出 `XACK` 清除 PEL。
- **注入毒藥資料（Stream `XADD`，刻意缺少 `eventId`、`userId`、`productId`）**：
  ```json
  {
    "corruptedField": "POISON-DATA-999"
  }
  ```
- **操作步驟**（以 `maxRetries = 2` 為例）：
  1. 初次消費失敗（`deliveryCount = 1`），停留在 PEL。
  2. 經過第 1 次逾時搶佔重試失敗（`deliveryCount = 2`），仍停留在 PEL，DLQ 尚未寫入。
  3. 經過第 2 次逾時搶佔重試失敗（`deliveryCount = 3`），仍停留在 PEL，DLQ 尚未寫入。
  4. 下輪掃描偵測 `deliveryCount (3) > maxRetries (2)`，觸發死信轉發與原群組 `XACK`。
- **預期結果**：
  - Server Log 印出 `☠️ [BL-03 死信告警]`（`ERROR` 層級）。
  - **原群組 PEL**：`XPENDING <stream> <group>` 歸零（`0`）。
  - **死信佇列（`stream:dlq:orders`）**：新增 **1 筆**完整診斷紀錄：
    ```json
    {
      "originalStream": "stream:outbound:orders",
      "originalGroup": "order-service-group",
      "originalMessageId": "<原 MessageID>",
      "originalConsumer": "<最後持有之 Consumer>",
      "deliveryCount": "3",
      "errorReason": "IllegalArgumentException: 建單事件缺少必要欄位 (eventId / userId / productId)",
      "failedAt": "<UTC ISO-8601>",
      "payloadJson": "{\"corruptedField\":\"POISON-DATA-999\"}"
    }
    ```

---

### RDLQ-05：無外部依賴純單元邏輯驗證
- **測試類別**：`FlashSaleOrderConsumerRecoveryUnitTest`
- **涵蓋斷言**：
  1. 自身 Pending `0-0` 恢復成功並 `XACK`（BL-01）
  2. 預設自動命名穩定性與前綴檢核（BL-01）
  3. 逾時訊息未超限時經 `XCLAIM` 搶佔成功並 `XACK`，不進 DLQ（BL-02）
  4. 逾時訊息超過 `maxRetries` 時不呼叫 UseCase，直接寫入 DLQ 並 `XACK`（BL-03）

---

## 3. Redis 與 MySQL 診斷驗證指令

### Redis Stream / PEL / DLQ 檢查
```bash
# 1. 查看原群組未 ACK 的 Pending 摘要（恢復／轉 DLQ 後應為 0）
redis-cli -h localhost -p 6379 -a 0935 XPENDING stream:outbound:orders order-service-group

# 2. 查看死信佇列目前總筆數
redis-cli -h localhost -p 6379 -a 0935 XLEN stream:dlq:orders

# 3. 讀取死信佇列最新 10 筆毒藥訊息詳情
redis-cli -h localhost -p 6379 -a 0935 XREVRANGE stream:dlq:orders + - COUNT 10
```

### MySQL 落庫驗證 SQL
```sql
USE redis_flash_sale;

-- 確認由 BL-01 / BL-02 補償恢復的訂單已安全落庫
SELECT id, order_id, BIN_TO_UUID(source_event_id) AS source_event_id, user_id, product_id, status, created_at
FROM flash_sale_orders
WHERE user_id LIKE 'USER-LIVE-RECOVERY-%'
ORDER BY id DESC;
```

---

## 4. 執行腳本

| 腳本路徑 | 適用環境 | 支援模式 |
| :--- | :--- | :--- |
| [run-stream-recovery-dlq-tests.ps1](scripts/run-stream-recovery-dlq-tests.ps1) | Windows PowerShell 5.1 / 7+ | `-Mode unit` / `integration` / `live` / `all`（`live` 模式內建 RESP TCP，免裝 `redis-cli`） |
| [run-stream-recovery-dlq-tests.sh](scripts/run-stream-recovery-dlq-tests.sh) | Git Bash / Linux / macOS | `unit` / `integration` / `live` |

### Windows PowerShell 執行範例
```powershell
# 1. 純單元測試（預設，不需啟動 MySQL / Redis）
.\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode unit

# 2. 實機 MySQL + Redis 整合測試（完整涵蓋 RDLQ-01 ~ RDLQ-04）
.\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode integration

# 3. 對運行中應用進行活體注入測試（建議搭配第 1.2 節快速參數啟動應用）
.\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode live -WaitTimeoutSeconds 25
```

### Bash 執行範例
```bash
chmod +x doc/testing/scripts/run-stream-recovery-dlq-tests.sh
./doc/testing/scripts/run-stream-recovery-dlq-tests.sh unit
./doc/testing/scripts/run-stream-recovery-dlq-tests.sh integration
./doc/testing/scripts/run-stream-recovery-dlq-tests.sh live
```
