# Redis Stream 非同步落庫與消費冪等測試文件

本文件獨立規範 `StreamEventPublisherPort`、`FlashSaleOrderConsumer` 與 `OrderApplicationService` 的**事件驅動非同步削峰落庫**測試情境，驗證訊息發佈、修剪上限、Consumer Group 手動 ACK 與 At-Least-Once 消費冪等性。

> 相關知識文件：[redis-stream-event-publishing.md](../knowledge/redis-stream-event-publishing.md)｜後續補償待辦：[backlog.md](../backlog.md)

---

## 1. 核心架構與資料流

1. **發佈端（`RedissonStreamPublisherAdapter`）**：呼叫 `XADD stream:outbound:orders MAXLEN ~ 10000 ...`，回傳唯一 `MessageId`。
2. **消費端（`FlashSaleOrderConsumer`）**：以 Pull-Based 阻塞長輪詢（`neverDelivered()`、`count(10)`、`timeout(2s)`）向 `order-service-group` 拉取新事件。
3. **冪等落庫（`OrderApplicationService`）**：
   - 先查 `existsBySourceEventId(eventId)`，若重複則採「幽靈處理（Phantom Processing）」直接返回以利外層發出 `XACK`。
   - MySQL `flash_sale_orders.source_event_id` 設有 `UNIQUE` 唯一索引作為最終防線。
4. **手動 ACK**：僅於 `@Transactional` 落庫成功提交後才呼叫 `stream.ack(GROUP_NAME, messageId)`。

---

## 2. 測試案例與預期結果

### AS-01：發佈事件至 Redis Stream 與近似修剪上限（`MAXLEN ~`）
- **測試對象**：`RedissonStreamPublisherTest`
- **操作**：
  1. 發佈不限長度的領域事件（`maxLen = null`），驗證回傳非空 `MessageId` 且可自 Stream 讀回完整欄位。
  2. 連續發佈超過 `maxLen` 上限的事件，驗證 Stream 長度受控不致無限膨脹。
- **預期結果**：所有事件序列化欄位完整，無記憶體溢位風險。

### AS-02：端到端非同步削峰落庫與手動 ACK 清除 PEL
- **操作**：透過 `POST /api/v1/flash-sales/purchase` 觸發 10 筆成功搶購（例如 100 人搶 10 件）。
- **預期結果**：
  - API 立即回應（不等待 MySQL 寫入），達成流量削峰。
  - 約 1 ~ 2 秒內背景 Consumer 消費完成，MySQL `flash_sale_orders` 精準新增 **10 筆**狀態為 `PENDING_PAYMENT` 的訂單。
  - Redis `XPENDING stream:outbound:orders order-service-group` 顯示未 ACK 數量為 **`0`**。

### AS-03：At-Least-Once 重複投遞冪等防禦驗證
- **操作**：使用相同的 `eventId`（UUID）連續兩次呼叫 `CreateOrderUseCase.process(event)`（或模擬 Stream 重複投遞）。
- **預期結果**：
  - 第 1 次成功建立訂單並寫入 MySQL。
  - 第 2 次命中 `existsBySourceEventId(eventId)`，記錄 `WARN` 日誌後**正常返回（不拋異常）**，外層 Consumer 順利發送 `XACK` 清除 PEL。
  - MySQL `flash_sale_orders` 中該 `source_event_id` 僅存在 **1 筆**資料。

### AS-04：優雅停機（Graceful Shutdown）驗證
- **操作**：於 Consumer 阻塞輪詢期間停止 Spring Boot 應用。
- **預期結果**：`@PreDestroy` 呼叫 `executorService.shutdownNow()`，背景執行緒攔截 `InterruptedException` / `RedissonShutdownException` 後安靜跳出迴圈，無未預期錯誤堆疊與執行緒洩漏。

---

## 3. Redis Stream 與 MySQL 對帳指令

### Redis Stream 狀態診斷
```bash
# 1. 查看目前 Stream 總訊息數
redis-cli -h localhost -p 6379 -a 0935 XLEN stream:outbound:orders

# 2. 查看 Consumer Group 消費進度、Pending 數與 Lag
redis-cli -h localhost -p 6379 -a 0935 XINFO GROUPS stream:outbound:orders

# 3. 查看尚未 ACK 的 Pending 摘要（正常處理完成應為 0）
redis-cli -h localhost -p 6379 -a 0935 XPENDING stream:outbound:orders order-service-group
```

### MySQL 落庫對帳 SQL
```sql
USE redis_flash_sale;

-- 檢查已落庫訂單與來源事件 UUID
SELECT id, order_id, BIN_TO_UUID(source_event_id) AS source_event_id, user_id, product_id, status, created_at
FROM flash_sale_orders
ORDER BY id DESC
LIMIT 20;

-- 確認無重複 source_event_id（資料庫 UNIQUE 索引已保證應為 0 筆）
SELECT BIN_TO_UUID(source_event_id) AS event_id, COUNT(*) AS cnt
FROM flash_sale_orders
GROUP BY source_event_id
HAVING COUNT(*) > 1;
```

---

## 4. 執行方式

```powershell
# 1. 執行三層重試與 DLQ 單元測試（免外部依賴）
.\mvnw.cmd test "-Dtest=FlashSaleOrderConsumerRecoveryUnitTest"

# 2. 執行三層重試、跨實例搶佔與死信佇列實機整合測試（需啟動 MySQL + Redis）
.\mvnw.cmd test "-Dtest=FlashSaleOrderConsumerRecoveryIntegrationTest"

# 3. 執行 Stream 發佈與修剪測試
.\mvnw.cmd test "-Dtest=RedissonStreamPublisherTest"

# 4. 執行端到端併發搶購與 MySQL 非同步落庫驗證（請先關閉外部本機 8080 服務避免共用 Consumer Group）
.\mvnw.cmd test "-Dtest=FlashSaleConcurrencyIntegrationTest"
```
