# 擴充設計文件：Redis Stream 三層可靠消費、PEL 補償重試與死信佇列（DLQ）

## 1. 背景與設計目標

原始 MVP 的 `FlashSaleOrderConsumer` 採隨機 UUID 作為 `consumerName`，並僅以 `neverDelivered()`（`>`）拉取新訊息。在生產環境中存在三個可靠性缺口：
1. **重啟無法恢復自身未完成任務**：實例崩潰重啟後換了新 UUID，原 PEL（Pending Entries List）殘留訊息無法自動重試。
2. **故障實例訊息永久滯留**：若某實例下線或處理失敗未發 `XACK`，主迴圈 `>` 永遠不會再拉取該訊息。
3. **毒藥訊息（Poison Pill）阻塞與 PEL 膨脹**：永久無法反序列化或違反約束的訊息若無限重試，會消耗系統資源並使 PEL 持續成長。

本次依 [backlog.md](../backlog.md) 的 **BL-01 ~ BL-03**，完成三層補償與死信架構設計：
- **第一層（BL-01）**：穩定可預測的 `consumerName` + 啟動時自身 Pending（`0-0`）恢復。
- **第二層（BL-02）**：背景補償排程定期掃描群組逾時 PEL（`XPENDING`），透過 `XCLAIM` 跨實例搶佔重試。
- **第三層（BL-03）**：檢查 `deliveryCount > maxRetries` 上限，轉發至死信 Stream（`stream:dlq:orders`）並對原 Stream 發出 `XACK` 清除 PEL。

### 1.1 什麼是 PEL（Pending Entries List）？

**PEL（Pending Entries List，待處理項目清單）** 是 Redis Stream 為每一個 **Consumer Group** 內部維護的「**已領走、但尚未確認結案（`XACK`）的訊息清單**」。

可以把它想像成餐廳廚房的「**出餐掛單夾**」：
- 服務生（Consumer）接了一張單去處理（`XREADGROUP ... >`）→ 單子**掛進 PEL**。
- 處理完成並寫入 MySQL 後回報結案（`XACK`）→ 單子**從 PEL 移除**。
- 如果服務生處理到一半當機沒回報 → 單子會**一直留在 PEL**，不會憑空消失。

每筆停留在 PEL 的項目，Redis 會自動追蹤 4 個關鍵欄位：

| 欄位 | 意義 | 在本模組的用途 |
| :--- | :--- | :--- |
| `messageId` | 未結案訊息的唯一 ID | 精準定位重試或轉發死信的對象 |
| `consumerName` | 目前領走該訊息的實例名稱 | **BL-01**：靠固定名稱讓重啟後的同實例認領回自己的未結案單 |
| `idleTime` | 領走後已閒置多少毫秒未 ACK | **BL-02**：超過 `claimMinIdleTime`（預設 30s）即判定逾時，由其他實例 `XCLAIM` 接手 |
| `deliveryCount` | 累計被投遞／搶佔的總次數 | **BL-03**：超過 `maxRetries`（預設 3 次）即判定為毒藥訊息，轉入 DLQ 並 `XACK` |

常用檢視指令（正常消費完畢時總數應為 `0`）：
```bash
redis-cli -h localhost -p 6379 -a 0935 XPENDING stream:outbound:orders order-service-group
```

### 1.2 淺顯易懂的情境範例：秒殺訂單的三個故障劇本

假設雙 11 秒殺開跑，後端有兩台訂單服務實例 **`Pod-A`** 與 **`Pod-B`** 一起消化 `stream:outbound:orders`（設定 `claimMinIdleTime = 30s`、`maxRetries = 3`）：

- **劇本 A（對應 BL-01：自己重啟，接回沒做完的單）**
  1. 小明搶購 Apple Watch 成功，事件進入 Stream。
  2. `Pod-A` 領走這張單（掛進 PEL：`consumer=Pod-A, deliveryCount=1`），結果**還沒寫進 MySQL 就突然重啟**。
  3. 5 秒後 `Pod-A` 重新開機，因為採用**固定名稱 `Pod-A`**，開機第一件事就是先查掛單夾上屬於自己的未結案單（`0-0`），馬上把小明的單補寫進 MySQL 並喊 `XACK` 結案，完全不用等 30 秒逾時！

- **劇本 B（對應 BL-02 + 冪等性：同事陣亡，活著的人來接手）**
  1. 小華搶購成功，`Pod-A` 領走單子後直接**硬體故障永久下線**（即使 `Pod-A` 其實已經寫完 MySQL，只差最後一步沒來得及發 `XACK`）。
  2. 30 秒後，`Pod-B` 的背景補償排程巡邏掛單夾（`XPENDING`），發現這張單已經閒置 30 秒沒人理，立刻用 `XCLAIM` 搶過來接手（`deliveryCount` 變為 `2`）。
  3. `Pod-B` 執行建單：
     - 若 `Pod-A` 當時還沒寫 DB → `Pod-B` 順利補寫進 MySQL 並 `XACK`。
     - 若 `Pod-A` 當時其實已寫完 DB → `OrderApplicationService` 靠 `sourceEventId` 冪等檢核發現單子已存在，不重複建單，直接回報成功並 `XACK` 清掉掛單！

- **劇本 C（對應 BL-03：遇到壞掉的單，移到異常本不卡死大家）**
  1. 某個上游異常塞進一筆**缺少 `productId` 的損毀事件（毒藥訊息）**。
  2. 首次消費失敗（`deliveryCount = 1`），之後每隔 30 秒被補償排程重試第 1、2、3 次皆失敗（`deliveryCount` 累加到 `4`）。
  3. 下一輪掃描發現 `deliveryCount (4) > maxRetries (3)`，系統判定這張單靠重試救不回來，於是將完整原始內容與失敗原因抄錄進**死信佇列 `stream:dlq:orders`**、印出 `ERROR` 告警通知工程師人工排查，同時對原掛單夾喊 `XACK` 結案，確保 PEL 歸零、不影響後面數萬筆正常秒殺訂單！

---

## 2. 元件結構與架構分層

對齊工作區 [AGENTS.md](../../.agnents/AGENTS.md) 分層規範：

| 層級 | 類別路徑 | 職責說明 |
| :--- | :--- | :--- |
| **Configuration Layer** | `config/OrderStreamProperties.java` | 集中管理 `app.stream.order.*` 參數，並提供 `resolveConsumerName()` 穩定命名邏輯 |
| **Presentation / Driving Adapter** | `iface/event/FlashSaleOrderConsumer.java` | 協調 Consumer Group 初始化、第一層啟動恢復、第二／三層排程補償、主消費迴圈與 `@PreDestroy` 優雅停機 |
| **Application Layer** | `application/port/in/CreateOrderUseCase.java`<br>`application/service/OrderApplicationService.java` | 承接反序列化後的事件並以 `sourceEventId` 執行冪等落庫（幽靈處理 + DB `UNIQUE` 雙重防線） |

---

## 3. 配置參數設計（`OrderStreamProperties`）

前綴：`app.stream.order`

| 屬性鍵 | 型別 | 預設值 | 說明 |
| :--- | :---: | :---: | :--- |
| `stream-key` | `String` | `stream:outbound:orders` | 主訂單事件 Redis Stream Key |
| `dlq-stream-key` | `String` | `stream:dlq:orders` | 死信佇列 Redis Stream Key |
| `group-name` | `String` | `order-service-group` | Consumer Group 名稱 |
| `consumer-name` | `String` | *(留空)* | 固定 Consumer 識別碼；留空時自動組合 `${spring.application.name}-${HOSTNAME/COMPUTERNAME}` |
| `batch-size` | `int` | `10` | 單次拉取或補償掃描最大批次筆數 |
| `poll-timeout` | `Duration` | `2s` | 主消費長輪詢阻塞逾時時間 |
| `claim-min-idle-time` | `Duration` | `30s` | PEL 訊息被視為逾時可搶佔的最小閒置時間 |
| `claim-interval` | `Duration` | `15s` | 背景補償排程掃描週期 |
| `max-retries` | `int` | `3` | 最大重試次數（不含首次消費；當 `deliveryCount > maxRetries` 轉入 DLQ） |
| `dlq-max-len` | `int` | `10000` | 死信 Stream 近似最大保留筆數（`MAXLEN ~`） |
| `recovery-enabled` | `boolean` | `true` | 是否啟用第一層啟動恢復與第二／三層背景補償排程 |
| `auto-start` | `boolean` | `true` | 是否於 `ApplicationReadyEvent` 自動啟動背景執行緒（整合測試可設 `false` 精準手動觸發） |

### 穩定 Consumer 命名優先序（BL-01）
1. 顯式設定 `app.stream.order.consumer-name`（非空白）。
2. 環境變數 `HOSTNAME`（Linux / Docker / Kubernetes Pod 名稱）。
3. 環境變數 `COMPUTERNAME`（Windows 主機名稱）。
4. `InetAddress.getLocalHost().getHostName()`（失敗時降級為 `local-node`）。
5. 組合格式：`{applicationName}-{host}`，並將非 `[a-zA-Z0-9._-]` 字元替換為 `_`。

---

## 4. 三層補償核心流程與時序圖

### 4.1 啟動與執行生命週期

```mermaid
flowchart TD
    Start["ApplicationReadyEvent 觸發"] --> InitGroup["initConsumerGroup: XGROUP CREATE ... MKSTREAM"]
    InitGroup --> CheckAuto{"autoStart == true?"}
    CheckAuto -- 否 --> EndInit["結束自動啟動 (供測試手動呼叫)"]
    CheckAuto -- 是 --> CheckRec{"recoveryEnabled == true?"}
    CheckRec -- 是 --> L1["第一層 BL-01: recoverOwnPendingMessages (0-0 推進游標)"]
    L1 --> Sched["啟動 ScheduledExecutorService (每 claimInterval 執行第二/三層)"]
    CheckRec -- 否 --> MainLoop
    Sched --> MainLoop["主消費迴圈: XREADGROUP ... neverDelivered (>)"]
    MainLoop --> Process["反序列化驗證 -> CreateOrderUseCase (冪等落庫) -> XACK"]
```

### 4.2 第二、三層逾時搶佔重試與死信轉發時序（BL-02 & BL-03）

```mermaid
sequenceDiagram
    autonumber
    participant Sched as recoveryScheduler
    participant Consumer as FlashSaleOrderConsumer
    participant Origin as Redis Stream (stream:outbound:orders)
    participant UseCase as CreateOrderUseCase
    participant DLQ as Redis Stream (stream:dlq:orders)

    Sched->>Consumer: 定時觸發 reclaimTimedOutPendingMessages()
    Consumer->>Origin: XPENDING group MIN MAX count IDLE claimMinIdleTime
    Origin-->>Consumer: List<PendingEntry> (含 id, consumer, idleTime, deliveryCount)

    loop 逐筆檢視逾時 PendingEntry
        alt deliveryCount > maxRetries (BL-03 毒藥訊息)
            Consumer->>Origin: XRANGE messageId messageId COUNT 1 (不增加 deliveryCount)
            Origin-->>Consumer: 原始 Payload
            Consumer->>DLQ: XADD stream:dlq:orders MAXLEN ~ dlqMaxLen (含元資料與 errorReason)
            DLQ-->>Consumer: DLQ Message ID
            Consumer->>Origin: XACK group messageId (清除原 PEL)
            Note over Consumer: 記錄 ERROR 死信告警日誌
        else deliveryCount <= maxRetries (BL-02 跨實例搶佔)
            Consumer->>Origin: XCLAIM group consumerName minIdleMs messageId (deliveryCount + 1)
            Origin-->>Consumer: 認領成功之 Payload
            Consumer->>UseCase: process(OrderCreatedOutboundEvent) (含 sourceEventId 冪等防重)
            alt 落庫成功或冪等幽靈放行
                Consumer->>Origin: XACK group messageId (移除 PEL)
            else 處理仍失敗
                Note over Consumer: 記錄 lastFailureReasons，保留於 PEL 待下輪掃描
            end
        end
    end
```

---

## 5. 關鍵邊界防禦設計

### 5.1 第一層啟動恢復（`0-0`）防死循環機制
- 原生 `XREADGROUP GROUP g c COUNT n STREAMS s 0-0` 若某筆 Pending 訊息重試依然失敗（未 ACK），下次再傳 `0-0` 會永遠讀到同一筆導致啟動卡死。
- **解法**：迴圈內將游標 `cursor` 每次推進為當筆 `messageId`（`StreamReadGroupArgs.greaterThan(cursor)`），確保啟動階段對每筆自身殘留訊息**最多掃描一次**，失敗者交由後續背景補償排程接手；同時啟動恢復亦先檢查 `deliveryCount > maxRetries`，避免重啟造成毒藥訊息繞過上限。

### 5.2 毒藥訊息檢核與失敗原因追蹤
- `processMessage` 在交給 `CreateOrderUseCase` 前先檢核 `payloadMap` 非空，且反序列化後的 `OrderCreatedOutboundEvent` 必須包含有效 `eventId`、`userId`、`productId`，否則拋出 `IllegalArgumentException`。
- 以有界（上限 1,000 筆防記憶體洩漏）的 `ConcurrentHashMap<StreamMessageId, String> lastFailureReasons` 暫存最近異常摘要；`XACK` 或轉入 DLQ 後即刻清除。

### 5.3 `deliveryCount` 轉換規則（以 `maxRetries = 2` 為例）
1. 主迴圈首次投遞失敗：`deliveryCount = 1`
2. 第 1 次逾時搶佔重試：`XCLAIM` 將 `deliveryCount` 遞增為 `2` → 若仍失敗，留在 PEL
3. 第 2 次逾時搶佔重試：`XCLAIM` 將 `deliveryCount` 遞增為 `3` → 若仍失敗，留在 PEL
4. 下次掃描檢出 `deliveryCount (3) > maxRetries (2)` → 改以 `XRANGE` 讀取原 Payload，寫入 DLQ 並執行 `XACK`，原群組 PEL 歸零。

### 5.4 死信佇列（`stream:dlq:orders`）資料結構

| 欄位名稱 | 範例值 | 說明 |
| :--- | :--- | :--- |
| `originalStream` | `stream:outbound:orders` | 來源主 Stream Key |
| `originalGroup` | `order-service-group` | 來源 Consumer Group |
| `originalMessageId` | `1798476695003-0` | 原始訊息 ID |
| `originalConsumer` | `dead-instance-88` | 最後持有該訊息的消費者名稱 |
| `deliveryCount` | `4` | 累計投遞次數 |
| `errorReason` | `IllegalArgumentException: 建單事件缺少必要欄位...` | 最近一次處理失敗摘要 |
| `failedAt` | `2026-12-29T11:38:00Z` | 轉入死信時間（UTC ISO-8601） |
| `payloadJson` | `{"corruptedField":"POISON-DATA-999"}` | 原始事件 Payload JSON 序列化內容 |

### 5.5 雙執行緒優雅停機（Graceful Shutdown）
- 主消費迴圈（`order-stream-consumer`）與補償排程（`order-stream-recovery`）各自使用獨立 Daemon 單執行緒池。
- `@PreDestroy` 的 `stopConsuming()` 先停止 `recoveryScheduler` 再中斷 `consumerExecutor`，並統一攔截 `InterruptedException` 與 `RedissonShutdownException` 安靜退出。

---

## 6. 測試驗證矩陣

| 測試類別 | 類型 | 驗證涵蓋情境 |
| :--- | :---: | :--- |
| `FlashSaleOrderConsumerRecoveryUnitTest` | 純單元測試（Mockito，免外部依賴） | BL-01 啟動恢復與固定自動命名、BL-02 跨實例搶佔重試、BL-03 超限轉發 DLQ 並 `XACK` |
| `FlashSaleOrderConsumerRecoveryIntegrationTest` | 實機整合測試（MySQL + Redis，獨立測試 Stream Key） | 實機 `0-0` 啟動恢復落庫、跨實例逾時搶佔（未逾時不搶／逾時搶佔）、DB 已提交未 ACK 冪等幽靈放行、毒藥訊息重試 2 次後進入 `stream:test:recovery:dlq` 且原 PEL 精準歸零 |

執行指令：
```powershell
# 純單元測試（不需啟動 MySQL / Redis）
.\mvnw.cmd test "-Dtest=FlashSaleOrderConsumerRecoveryUnitTest"

# 實機整合測試（需啟動本機 MySQL 與 Redis）
.\mvnw.cmd test "-Dtest=FlashSaleOrderConsumerRecoveryIntegrationTest"
```
