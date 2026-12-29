# 專案待辦清單（Backlog）

本文件追蹤 `redis-mvp` 後續計畫強化的工程項目與生產級能力演進。

---

## Redis Stream 可靠消費與補償強化

> 參考知識文件：[redis-stream-event-publishing.md](knowledge/redis-stream-event-publishing.md)（4.2 節）

### BL-01：Consumer 固定識別名稱與啟動恢復（第一層：讀取自身 Pending `0-0`）
- **優先級**：High
- **狀態**：`DONE`
- **背景**：目前 `FlashSaleOrderConsumer` 以隨機 UUID 產生 `consumerName`，重啟後無法認領自身上次當機前未 ACK 的 Pending 訊息。
- **任務項目**：
  - [x] 支援透過設定檔／環境變數（`app.stream.order.consumer-name` 或自動組合 `spring.application.name` + `HOSTNAME` / `COMPUTERNAME`）產生穩定可預測的 `consumerName`（`OrderStreamProperties`）。
  - [x] 啟動主消費迴圈前，先以 `StreamMessageId.ALL`（`0-0`）拉取自身尚未 ACK 的 PEL 訊息並完成重試與 ACK（`FlashSaleOrderConsumer.recoverOwnPendingMessages()`）。
- **驗收條件**：
  - 已透過 `FlashSaleOrderConsumerRecoveryUnitTest` 驗證通過，並提供實機整合測試 `FlashSaleOrderConsumerRecoveryIntegrationTest`。

---

### BL-02：跨實例逾時搶佔重試排程（第二層：`XAUTOCLAIM` / `XPENDING` + `XCLAIM`）
- **優先級**：High
- **狀態**：`DONE`
- **背景**：主迴圈使用 `neverDelivered()`（`>`）只拉取新訊息，當實例永久下線或處理失敗時，未 ACK 訊息會長期滯留於 PEL，不會自動重試。
- **任務項目**：
  - [x] 新增背景補償排程（`ScheduledExecutorService`，透過 `app.stream.order.claim-interval` 與 `claim-min-idle-time` 配置）。
  - [x] 掃描 `order-service-group` 的 PEL（`StreamPendingRangeArgs`），針對 `idleTime >= minIdleTime`（預設 30 秒）之訊息執行 `XCLAIM` 認領（`FlashSaleOrderConsumer.reclaimTimedOutPendingMessages()`）。
  - [x] 重新交由 `CreateOrderUseCase.process(event)` 處理（沿用既有 `sourceEventId` 冪等防重），成功後執行 `XACK`。
- **驗收條件**：
  - 已透過 `FlashSaleOrderConsumerRecoveryUnitTest` 驗證通過，並於 `FlashSaleOrderConsumerRecoveryIntegrationTest` 涵蓋逾時搶佔與冪等幽靈 ACK 場景。

---

### BL-03：最大重試次數上限與死信佇列（第三層：Dead Letter Queue, DLQ）
- **優先級**：Medium
- **狀態**：`DONE`
- **背景**：遇到無法修復的毒藥訊息（Poison Pill，如反序列化永久失敗或非法資料），若持續重試會造成 PEL 膨脹與資源浪費。
- **任務項目**：
  - [x] 檢查 Pending 訊息的 `deliveryCount`（投遞次數），透過 `app.stream.order.max-retries` 配置上限（預設 `3`）。
  - [x] 超過重試上限時，將原始 Payload、原 `messageId`、`originalConsumer`、`deliveryCount` 與 `errorReason` 寫入死信 Stream（`stream:dlq:orders`，`dlqMaxLen = 10000`）。
  - [x] 轉發死信成功後對原 Stream 執行 `XACK` 清除 PEL，並記錄 `ERROR` 告警日誌。
  - [x] 補上單元與整合測試驗證：超過上限的毒藥訊息會進入死信 Stream 且原群組 PEL 歸零。
- **驗收條件**：
  - 已透過 `FlashSaleOrderConsumerRecoveryUnitTest` 驗證通過，並於 `FlashSaleOrderConsumerRecoveryIntegrationTest` 涵蓋完整端到端毒藥訊息流轉 DLQ 驗證。
