# Redis Stream 事件發佈與消費機制知識筆記（StreamEventPublish）

本文件針對本專案中 `StreamEventPublisherPort`、`RedissonStreamPublisherAdapter` 與 `FlashSaleOrderConsumer` 所採用的 **Redis Stream** 機制，整理其運作原理、Pull / Push 模型歸屬、訊息是否會丟失、PEL 重試與死信（DLQ）設計，以及實務選型對照。

---

## 1. 什麼是 Redis Stream？在本專案的角色

Redis 5.0 引入的 **Stream** 是一種**僅追加（Append-Only）的日誌型資料結構**，設計靈感來自 Apache Kafka。相較於傳統 Redis Pub/Sub（發後即忘、離線即丟）與 List（無 Consumer Group、缺乏 ACK 追蹤），Redis Stream 提供：

- 訊息持久化儲存與唯一遞增 ID（`<毫秒時間戳>-<序號>`）
- **Consumer Group（消費者群組）** 支援多實例競爭消費與水平擴展
- **PEL（Pending Entries List）** 追蹤「已投遞但尚未 ACK」的訊息
- 支援依 ID 回溯與重放（Replay）

### 本專案架構對照

```mermaid
sequenceDiagram
    autonumber
    participant Svc as FlashSaleApplicationService
    participant Pub as RedissonStreamPublisherAdapter
    participant Stream as Redis Stream (stream:outbound:orders)
    participant PEL as Pending Entries List (order-service-group)
    participant Consumer as FlashSaleOrderConsumer
    participant OrderSvc as OrderApplicationService
    participant DB as MySQL (flash_sale_orders)

    Svc->>Pub: publish(PublishOutboundEventCommand)
    Pub->>Stream: XADD stream:outbound:orders MAXLEN ~ 10000 ...
    Stream-->>Pub: 回傳 Message ID

    loop 背景長輪詢 Pull (BLOCK 2s, COUNT 10)
        Consumer->>Stream: XREADGROUP GROUP order-service-group consumer-id >
        Stream-->>Consumer: 投遞新訊息 (同時寫入 PEL)
        Stream->>PEL: 記錄 messageId, consumer, idleTime, deliveryCount=1
        Consumer->>OrderSvc: process(OrderCreatedOutboundEvent)
        OrderSvc->>DB: 1. 檢查 sourceEventId 冪等性<br/>2. @Transactional 寫入訂單
        alt 落庫成功 (或重複事件幽靈處理)
            DB-->>OrderSvc: COMMIT
            Consumer->>Stream: XACK order-service-group messageId
            Stream->>PEL: 從 PEL 移除該筆記錄
        else 發生異常 / Consumer 當機
            OrderSvc-->>Consumer: 拋出 Exception (不發 ACK)
            Note over PEL: 訊息持續留在 PEL 等待補償重試或人工處理
        end
    end
```

對應程式碼位置：
- 發佈端 Port / Adapter：`StreamEventPublisherPort` / `RedissonStreamPublisherAdapter`
- 消費端：`FlashSaleOrderConsumer`（使用 `StreamReadGroupArgs.neverDelivered().count(10).timeout(Duration.ofSeconds(2))`）
- 冪等落庫：`OrderApplicationService`（以 `sourceEventId` 搭配資料庫 `UNIQUE` 索引防重）

---

## 2. 屬於 Push-Based 還是 Pull-Based？

**明確答案：Redis Stream 屬於 Pull-Based（拉取模式），精確來說是「阻塞式長輪詢拉取（Long-Polling Pull）」。**

- **運作方式**：Redis Broker **不會**主動把新訊息推給消費者，而是由消費者（`FlashSaleOrderConsumer`）在背景執行緒主動發起 `XREADGROUP ... BLOCK 2000 COUNT 10 ... >` 向 Redis 拉取。若當下沒有新訊息，連線會在 Redis 端阻塞最多 2 秒，期間一旦有新訊息寫入就立刻返回，避免無效空轉。

### Push-Based vs Pull-Based 對照

| 比較維度 | Push-Based（例：Redis Pub/Sub、RabbitMQ 基本推模式） | Pull-Based（例：Redis Stream、Apache Kafka） |
| :--- | :--- | :--- |
| **主導權** | Broker 主動將訊息推送給 Consumer | Consumer 主動依自身節奏向 Broker 拉取 |
| **背壓控制（Backpressure）** | 較弱；高流量時若未設 QoS / Prefetch，容易把下游 Consumer 打爆 OOM | **天然具備背壓**；Consumer 依 DB 寫入能力控制 `COUNT`（本專案一次最多 10 筆），處理完才拉下一批 |
| **削峰填谷能力** | 較依賴額外限速設定 | **極佳**；秒殺瞬間萬筆寫入先緩衝在 Stream，背景 Consumer 平穩落庫 |
| **延遲特性** | 即時推播延遲極低 | 搭配 `BLOCK` 長輪詢時延遲同樣接近即時（毫秒級） |

---

## 3. Message 是否會丟失？全鏈路風險拆解

Redis Stream 在正常配置下提供 **At-Least-Once（至少一次投遞）** 語意，但**並非在任何災難場景下都 100% 不丟訊息**。必須從「生產端、Broker 端、消費端」三個環節分別檢視：

### 3.1 生產端（Producer → Redis）
- **可能丟失的情境**：
  1. 網路抖動或連線逾時導致 `XADD` 失敗。
  2. 在本專案秒殺流程中，若 `cacheStateManager.decrement(inventoryKey)` 已扣減庫存，但在執行 `streamPublisher.publish(command)` **之前** JVM 突然崩潰，則會出現「少了一件庫存但沒發出建單事件」。
- **強化對策**：
  - 確保發佈端具備失敗重試與告警記錄（或補償加回庫存）。
  - 進階高可靠場景可使用 **Lua Script** 將「檢查防重 + 扣減庫存 + `XADD` 發佈事件」封裝在 Redis 單一原子腳本內執行，徹底消除兩步之間的崩潰空窗。

### 3.2 Broker 端（Redis 本身）— 最容易忽略的丟失風險
1. **持久化機制（RDB / AOF）**：
   - Redis 以記憶體為主；若僅開 RDB 快照或採預設 AOF `appendfsync everysec`，機器突然斷電時**最多可能遺失約 1 秒內**尚未刷盤的訊息。
   - 若改為 `appendfsync always` 可趨近零遺失，但寫入吞吐會顯著下降。
2. **主從非同步複製（Master-Replica Async Replication）**：
   - Redis 主從複製預設為**非同步**。若 Master 剛寫完 `XADD` 尚未同步到 Replica 就宕機並切換主從，未同步的訊息會遺失（等同 Kafka `acks=1` 的風險）。
3. **`MAXLEN ~` 修剪導致截斷（本專案實務注意事項）**：
   - 本專案發佈端設定了 `maxLen = 10000`（`trimNonStrict().maxLen(10000)`）避免記憶體溢位。
   - **風險**：若消費端長時間停機或處理過慢，導致未消費積壓超過 10,000 筆，新寫入的訊息會將最舊且**尚未消費的訊息直接裁切掉**。
   - **對策**：監控 Stream 長度（`XLEN`）與積壓量（`XINFO GROUPS` 中的 `lag`），設定足夠大的上限，或針對不可遺失的金融訂單改採專業 MQ（Kafka / RocketMQ）。

### 3.3 消費端（Redis → Consumer → DB）
- **會丟失的反模式**：先發 `XACK` 再寫資料庫，或使用自動 ACK（`NOACK`），一旦寫 DB 失敗或進程被殺就會永久丟失訊息。
- **本專案做法（防丟正確模式）**：
  - `FlashSaleOrderConsumer` 採**手動 ACK**：必須等 `createOrderUseCase.process(event)`（`@Transactional` 寫入 MySQL 成功提交）後，才執行 `stream.ack(GROUP_NAME, messageId)`。
  - 若中途拋出異常或實例崩潰，該筆訊息會安穩保留在 **PEL** 中，不會因為異常而消失。

---

## 4. 重試機制（Retry）、PEL 與死信佇列（DLQ）

### 4.1 常見誤區：「不發 ACK，Redis 會自動重送嗎？」

**不會！這是使用 Redis Stream 最常踩的坑。**

- 在 `FlashSaleOrderConsumer` 中，我們呼叫的是 `StreamReadGroupArgs.neverDelivered()`（對應原生指令的 **`>`**）。
- **`>` 的語意是「只讀取從未投遞給任何消費者的新訊息」**。
- 一旦某筆訊息被讀取後處理失敗而沒有 `XACK`，它會停留在 **PEL（Pending Entries List）** 內；主迴圈持續使用 `>` 並**不會**把這筆失敗訊息重新拉出來！

### 4.2 生產級完整的三層重試與死信機制

若要將本 MVP 升級為生產級可靠消費，應補上以下三層補償機制：

1. **第一層：啟動恢復（讀取自身 Pending，ID = `0-0`）**
   - 若 Consumer 使用固定名稱（例如依 Pod 名稱而非隨機 UUID），重啟時可先以 `StreamMessageId.ALL`（`0-0`）讀回自己上次當機前未 ACK 的 Pending 訊息並重新處理。
2. **第二層：跨實例逾時搶佔重試（`XAUTOCLAIM` / `XPENDING` + `XCLAIM`）**
   - 啟動一個背景排程任務（例如每 10~30 秒執行一次），透過 **`XAUTOCLAIM`**（Redis 6.2+）掃描 `order-service-group` 的 PEL，將**閒置時間（`min-idle-time`）超過門檻（例如 30 秒）** 的訊息認領給存活實例重新執行 `createOrderUseCase.process(event)`。
   - 每次被認領，Redis 會自動將該筆訊息的 **`deliveryCount`（投遞次數）加 1**。
3. **第三層：重試上限與死信佇列（Dead Letter Queue, DLQ）**
   - 當某筆訊息的 `deliveryCount` 超過設定上限（例如 **3 次或 5 次**），通常屬於「毒藥訊息（Poison Pill）」（如 JSON 欄位格式錯誤、永久性業務異常），無限重試只會浪費資源。
   - 此時應將原始 Payload、MessageID 與錯誤原因寫入專屬死信 Stream（例如 `stream:dlq:orders`），再對原 Stream 發出 **`XACK`** 將其移出 PEL，並觸發監控告警供維運人工排查。

```mermaid
flowchart TD
    A["背景補償排程掃描 PEL (XPENDING / XAUTOCLAIM)"] --> B{"閒置時間 >= 30s?"}
    B -- 否 --> Z["略過，等待下次掃描"]
    B -- 是 --> C{"deliveryCount > 最大重試次數 (如 3 次)?"}
    C -- 是 --> D["轉發至死信佇列 stream:dlq:orders"]
    D --> E["對原 Stream 執行 XACK + 發送告警"]
    C -- 否 --> F["認領訊息並重新呼叫 CreateOrderUseCase"]
    F --> G{"處理是否成功?"}
    G -- 是 --> H["執行 XACK 移出 PEL"]
    G -- 否 --> I["保留於 PEL，待下輪逾時再重試"]
```

### 4.3 重試的必備前提：消費端冪等性（本專案已落實）

因為 **At-Least-Once + 重試** 必然可能讓同一筆事件被消費兩次（例如 DB 已 Commit 成功，但發 `XACK` 前網路斷線），消費端**必須保證冪等性**。本專案在 `OrderApplicationService` 已實作雙層防禦：
1. **應用層防重**：先檢查 `orderRepository.existsBySourceEventId(event.eventId())`，若已存在則採「幽靈處理（Phantom Processing）」直接正常返回，讓外層順利發出 `XACK` 清除 PEL。
2. **資料庫最終防線**：`flash_sale_orders.source_event_id` 設有 `UNIQUE` 唯一索引，即使極端併發雙重投遞也能在資料庫層徹底擋下重複建單。

---

## 5. Redis Stream vs Kafka vs RabbitMQ 選型參考

| 評估項目 | Redis Stream | Apache Kafka | RabbitMQ |
| :--- | :--- | :--- | :--- |
| **消費模型** | Pull-Based（阻塞長輪詢） | Pull-Based（批次拉取） | Push-Based（搭配 Prefetch） |
| **架構複雜度** | **極低**（已有 Redis 即可零成本啟用） | 較高（獨立叢集維運） | 中等 |
| **持久化與不丟保證** | 中（記憶體為主，受 AOF 與主從非同步複製限制） | **極高**（磁碟順序寫 + ISR 同步副本） | 高（磁碟持久化 + Quorum Queues） |
| **重試與 DLQ 支援** | 需自行基於 PEL + `XAUTOCLAIM` 實作 | 需搭配 Retry Topic / DLT（Spring Kafka 支援） | 原生支援 DLX（Dead Letter Exchange） |
| **最佳適用場景** | 輕量非同步解耦、秒殺 MVP、即時通知、已有 Redis 的中小型系統 | 高吞吐日誌、大數據串流、核心訂單／帳務事件匯流排 | 複雜路由規則、延遲佇列、需要細緻單筆 ACK 與原生 DLQ 的任務系統 |
