# 專案待辦清單（Backlog）

本文件追蹤 `redis-mvp` 後續計畫強化的工程項目與生產級能力演進。

---

## Redis Stream 可靠消費與補償強化

> 參考知識文件：[redis-stream-event-publishing.md](knowledge/redis-stream-event-publishing.md)（4.2 節）

### BL-01：Consumer 固定識別名稱與啟動恢復（第一層：讀取自身 Pending `0-0`）
- **優先級**：High
- **狀態**：`TODO`
- **背景**：目前 `FlashSaleOrderConsumer` 以隨機 UUID 產生 `consumerName`，重啟後無法認領自身上次當機前未 ACK 的 Pending 訊息。
- **任務項目**：
  - [ ] 支援透過設定檔／環境變數（如 `spring.application.name` + `HOSTNAME` / Pod 名稱）產生穩定可預測的 `consumerName`。
  - [ ] 啟動主消費迴圈前，先以 `StreamMessageId.ALL`（`0-0`）拉取自身尚未 ACK 的 PEL 訊息並完成重試與 ACK。
- **驗收條件**：
  - 模擬消費中斷未 ACK 後重啟同實例，殘留於 PEL 的訊息可自動重試落庫並自 PEL 移除。

---

### BL-02：跨實例逾時搶佔重試排程（第二層：`XAUTOCLAIM` / `XPENDING` + `XCLAIM`）
- **優先級**：High
- **狀態**：`TODO`
- **背景**：主迴圈使用 `neverDelivered()`（`>`）只拉取新訊息，當實例永久下線或處理失敗時，未 ACK 訊息會長期滯留於 PEL，不會自動重試。
- **任務項目**：
  - [ ] 新增背景補償排程（例如每 10 ~ 30 秒執行，間隔與閒置門檻可配置）。
  - [ ] 掃描 `order-service-group` 的 PEL，針對 `idleTime >= minIdleTime`（預設 30 秒）之訊息執行認領（`XAUTOCLAIM` 或 `XPENDING` + `XCLAIM`）。
  - [ ] 重新交由 `CreateOrderUseCase.process(event)` 處理（沿用既有 `sourceEventId` 冪等防重），成功後執行 `XACK`。
- **驗收條件**：
  - 寫入一筆首次刻意失敗的訊息後，經過設定的 `minIdleTime`，背景補償任務能自動搶佔重試並成功落庫 + `XACK`。

---

### BL-03：最大重試次數上限與死信佇列（第三層：Dead Letter Queue, DLQ）
- **優先級**：Medium
- **狀態**：`TODO`
- **背景**：遇到無法修復的毒藥訊息（Poison Pill，如反序列化永久失敗或非法資料），若持續重試會造成 PEL 膨脹與資源浪費。
- **任務項目**：
  - [ ] 檢查 Pending 訊息的 `deliveryCount`（投遞次數），可透過設定檔配置上限（例如 `app.stream.order.max-retries=3`）。
  - [ ] 超過重試上限時，將原始 Payload、原 `messageId`、`deliveryCount` 與錯誤摘要寫入死信 Stream（`stream:dlq:orders`）。
  - [ ] 轉發死信成功後對原 Stream 執行 `XACK` 清除 PEL，並記錄 `ERROR` 告警日誌。
  - [ ] 補上整合測試驗證：超過上限的毒藥訊息會進入 `stream:dlq:orders` 且原群組 PEL 歸零。
- **驗收條件**：
  - 模擬永久性異常訊息，重試達上限後自動移入 `stream:dlq:orders`，且原 `order-service-group` PEL 不再殘留該筆訊息。
