# 系統設計文件：秒殺搶購與非同步建單全鏈路流程（Flash Sale Order Flow）

本文件完整描述 `redis-mvp` 從「**前端送出搶購請求**」到「**MySQL 訂單正式落庫與狀態機流轉**」的端到端核心架構與設計細節，並串聯商品預熱（動靜分離）與 Redis Stream 三層可靠消費補償機制。

> 相關子模組設計文件：
> - 商品靜態詳情與庫存預熱（動靜分離）：[product-cache-aside-design.md](product-cache-aside-design.md)
> - Redis Stream 三層 PEL 補償與死信佇列（DLQ）：[redis-stream-recovery-dlq-design.md](redis-stream-recovery-dlq-design.md)

---

## 1. 整體架構與流量分層設計

面對高併發秒殺場景（例如萬人同時搶購百件商品），系統將處理流程切分為**同步熱路徑（純記憶體 Fast Path）**與**非同步落庫路徑（削峰填谷 Async Path）**，避免瞬間寫入流量直接擊垮關聯式資料庫。兩條路徑各自獨立如下：

### 1.1 同步熱路徑（純記憶體 Fast Path）

```mermaid
flowchart TD
    Client["前端 / 搶購客戶端"] --> Ctrl["FlashSaleController (POST /api/v1/flash-sales/purchase)"]
    Ctrl --> AOP{"1. RateLimitAspect (@FlashSaleRateLimit 令牌桶)"}
    AOP -- 超限 --> R429["Fast Fail: HTTP 429 Too Many Requests"]
    AOP -- 放行 --> Lock["2. DistributedLockerPort (lock:purchase:{userId})"]
    Lock --> Dup{"3. 檢查 user:purchased:{prod}:{user}"}
    Dup -- 已購買 --> RDup["HTTP 200: 無法重複購買"]
    Dup -- 未購買 --> Decr{"4. RAtomicLong DECR inventory:{prod}"}
    Decr -- "< 0 售完" --> RSold["HTTP 200: 商品已售完"]
    Decr -- ">= 0 搶購成功" --> Mark["標記已購買 (TTL 24h) + XADD stream:outbound:orders"]
    Mark --> R200["釋放鎖並立即回傳 HTTP 200: 搶購成功，處理中"]
```

同步熱路徑負責**承受外部瞬間湧入的極端併發流量**（例如 10,000 人在同一秒按下搶購），**全程不存取 MySQL**，所有檢核與扣減都在 Redis 記憶體內於毫秒級完成並立刻回應前端：

1. **AOP 宣告式限流（`RateLimitAspect`）**：在進入核心業務邏輯前，依 SpEL 解析出 `ratelimit:api:purchase:{userId}`，以令牌桶演算法限制單一使用者每秒最多 1 次請求；超限立即 **Fast Fail 回傳 `HTTP 429`**，把絕大部分外掛／惡意刷量擋在最外層。
2. **使用者級分散式鎖防連點（`DistributedLockerPort`）**：針對單一 `userId` 加鎖（`lock:purchase:{userId}`，最多等待 2 秒、持有租約 5 秒），確保同一個使用者即使同時穿透多筆請求，也只能串行進入臨界區，消除單人競態條件（Race Condition）。
3. **24 小時已購買防重檢核（`CacheStateManagerPort`）**：檢查 `user:purchased:{productId}:{userId}` 是否已存在；若已買過則直接回傳「無法重複購買」，不消耗庫存。
4. **原子遞減防超賣（`RAtomicLong.decrementAndGet`）**：放棄「先查庫存再扣減」的反模式，直接透過 Redis 單執行緒原子指令 `DECR inventory:{productId}` 扣減；若扣完 `< 0` 立即回傳「商品已售完」，保證萬人併發下**絕對零超賣**。
5. **發佈非同步建單事件並立即回應**：扣減成功後寫入 24 小時已購買標記，隨即將 `OrderCreatedOutboundEvent` 推入 Redis Stream（`XADD stream:outbound:orders MAXLEN ~ 10000`），釋放分散式鎖並立刻回應前端「搶購成功！系統處理中」，將耗時的資料庫寫入完全解耦。

### 1.2 非同步落庫路徑（削峰填谷 Async Path）

```mermaid
flowchart TD
    Stream["Redis Stream (stream:outbound:orders)"] --> Consumer["1. FlashSaleOrderConsumer (XREADGROUP 長輪詢拉取, 寫入 PEL)"]
    Consumer --> Valid{"2. 反序列化與必填欄位檢核"}
    Valid -- 格式損毀 --> Fail["保留於 PEL 等待補償重試"]
    Valid -- 有效事件 --> Idem{"3. OrderApplicationService (@Transactional 檢查 sourceEventId)"}
    Idem -- 已存在重複事件 --> Ack["4. 幽靈放行 -> 執行 XACK 移出 PEL"]
    Idem -- 新訂單事件 --> Save["Order.create() -> OrderEntity 寫入 MySQL flash_sale_orders"]
    Save -- Commit 成功 --> Ack
    Save -- DB 寫入異常 --> Fail
    Fail --> Retry{"5. 三層補償 (BL-01 啟動 0-0 / BL-02 逾時 XCLAIM)"}
    Retry -- "deliveryCount <= maxRetries" --> Valid
    Retry -- "deliveryCount > maxRetries" --> DLQ["BL-03 轉發死信 stream:dlq:orders + XACK + ERROR 告警"]
```

非同步落庫路徑負責**將高聳的搶購尖峰流量「削平」為資料庫能平穩消化的固定速率**，把真正搶到名額的少量成功訂單安全、精準地持久化至 MySQL：

1. **Pull-Based 背壓拉取（`FlashSaleOrderConsumer`）**：背景消費執行緒透過 `XREADGROUP ... COUNT 10 BLOCK 2000 >` 主動依自身處理能力拉取事件（每次最多 10 筆，無資料時阻塞等待 2 秒避免空轉），不會被瞬間暴增的事件推爆記憶體或打爆 MySQL 連線池。
2. **事件反序列化與毒藥檢核**：將 Stream Map 反序列化為 `OrderCreatedOutboundEvent`，並檢核 `eventId`、`userId`、`productId` 必填欄位，攔截格式損毀的毒藥訊息。
3. **雙重冪等交易落庫（`OrderApplicationService` + `Order`）**：於 `@Transactional` 交易內先查 `existsBySourceEventId(eventId)`——若因 At-Least-Once 重試導致事件重投，則採「幽靈處理」直接正常返回不重複建單；若為新事件，則透過 Pure Java `Order.create(...)` 建立待付款訂單聚合根，經 `OrderRepositoryAdapter` 轉為 `OrderEntity` 寫入 MySQL `flash_sale_orders`（搭配 `source_event_id` 唯一索引作為最終防線）。
4. **手動 `XACK` 確認結案**：唯有 MySQL 交易成功提交後，才向 Redis 發送 `XACK` 將該訊息移出 PEL；若寫入失敗或進程崩潰，訊息會安全留在 PEL 中不遺失。
5. **三層補償重試與死信兜底（BL-01 ~ BL-03）**：殘留於 PEL 的失敗訊息會依序由「同實例重啟 `0-0` 恢復」、「跨實例逾時 `XCLAIM` 搶佔重試」自動補償；若重試次數超過 `maxRetries` 上限，則自動轉發至死信佇列 `stream:dlq:orders` 並 `XACK` 清除原 PEL，同時發出 `ERROR` 告警供維運排查。

---

## 2. 端到端完整執行時序圖

```mermaid
sequenceDiagram
    autonumber
    participant Client as 使用者 / 壓測端
    participant Ctrl as FlashSaleController
    participant AOP as RateLimitAspect
    participant Svc as FlashSaleApplicationService
    participant Redis as Redis (Redisson)
    participant Consumer as FlashSaleOrderConsumer
    participant OrderSvc as OrderApplicationService
    participant DB as MySQL (flash_sale_orders)

    Note over Client,DB: 階段一：同步搶購熱路徑（零 MySQL 寫入）
    Client->>Ctrl: POST /api/v1/flash-sales/purchase {userId, productId}
    Ctrl->>Ctrl: @Validated 檢核 PurchaseRequest (@NotBlank)
    Ctrl->>AOP: purchase(userId, productId)
    AOP->>Redis: trySetRate + tryAcquire("ratelimit:api:purchase:{userId}")

    alt 超過限流門檻 (1次/秒)
        AOP-->>Client: 拋出 RateLimitExceededException -> HTTP 429
    else 通過限流
        AOP->>Svc: proceed()
        Svc->>Redis: tryLock("lock:purchase:{userId}", wait=2s, lease=5s)
        Note over Svc,Redis: 鎖內執行臨界區檢查與扣減
        Svc->>Redis: GET user:purchased:{productId}:{userId}
        alt 已購買過
            Svc-->>Client: HTTP 200 "您已經搶購過此商品，無法重複購買！"
        else 未購買
            Svc->>Redis: DECR inventory:{productId} (RAtomicLong.decrementAndGet)
            alt currentStock < 0
                Svc-->>Client: HTTP 200 "很抱歉，商品已售完！"
            else currentStock >= 0 (搶購成功)
                Svc->>Redis: SET user:purchased:{productId}:{userId} = true (TTL 24h)
                Svc->>Redis: XADD stream:outbound:orders MAXLEN ~ 10000 (OrderCreatedOutboundEvent)
                Svc->>Redis: UNLOCK lock:purchase:{userId}
                Svc-->>Client: HTTP 200 "搶購成功！系統處理中，請稍後至訂單中心查看付款資訊。"
            end
        end
    end

    Note over Consumer,DB: 階段二：非同步削峰落庫（背景執行緒獨立消化）
    Consumer->>Redis: XREADGROUP GROUP order-service-group {consumerName} COUNT 10 BLOCK 2000 >
    Redis-->>Consumer: 回傳訊息 (同步寫入 PEL)
    Consumer->>Consumer: 反序列化為 OrderCreatedOutboundEvent 並驗證必填欄位
    Consumer->>OrderSvc: process(event) [@Transactional]
    OrderSvc->>DB: SELECT EXISTS WHERE source_event_id = ?
    alt 重複事件 (At-Least-Once 重投)
        OrderSvc-->>Consumer: 幽靈處理直接返回 (不重複建單)
        Consumer->>Redis: XACK order-service-group messageId
    else 新事件
        OrderSvc->>OrderSvc: Order.create(eventId, userId, productId)
        OrderSvc->>DB: INSERT INTO flash_sale_orders (OrderEntity)
        DB-->>OrderSvc: Transaction COMMIT
        Consumer->>Redis: XACK order-service-group messageId (移出 PEL)
    end
```

---

## 3. 六角架構各層職責對照

| 架構分層 | 類別路徑 | 核心職責 |
| :--- | :--- | :--- |
| **Presentation (HTTP)** | `iface/rest/FlashSaleController.java`<br>`iface/dto/PurchaseRequest.java`, `PurchaseResponse.java` | 接收 HTTP 請求、執行 Jakarta Validation，透過 `PurchaseLimitedItemUseCase` 觸發應用層 |
| **Presentation (AOP)** | `iface/aspect/RateLimitAspect.java`<br>`infra/annotation/FlashSaleRateLimit.java` | 解析 SpEL 動態限流鍵，於業務邏輯前 Fast Fail 攔截過載請求 |
| **Presentation (Event)** | `iface/event/FlashSaleOrderConsumer.java` | Pull-Based 消費 `stream:outbound:orders`，執行手動 `XACK`、BL-01 啟動恢復、BL-02 跨實例搶佔與 BL-03 死信轉發 |
| **Presentation (Advice)** | `iface/exception/GlobalExceptionHandler.java` | 統一轉換例外為 JSON `ErrorResponse`（`400` / `404` / `409` / `429` / `500`） |
| **Application (Port In)** | `application/port/in/PurchaseLimitedItemUseCase.java`<br>`application/port/in/CreateOrderUseCase.java` | 定義搶購與非同步建單對外合約 |
| **Application (Service)** | `application/service/FlashSaleApplicationService.java`<br>`application/service/OrderApplicationService.java` | 編排搶購四層防護與非同步冪等建單交易流程 |
| **Application (Contract)** | `application/contract/command/PublishOutboundEventCommand.java`<br>`application/contract/event/OrderCreatedOutboundEvent.java` | 封裝跨邊界事件發佈命令與事件契約 |
| **Domain (Pure Java)** | `domain/order/aggregate/root/Order.java`<br>`domain/order/aggregate/vo/{OrderId,OrderStatus}.java`<br>`domain/order/event/*`, `domain/order/exception/*` | 純 Java 訂單聚合根、不變量檢核、狀態機與領域事件 |
| **Infrastructure** | `infra/adapter/{RateLimiter,DistributedLocker,CacheStateManager,RedissonStreamPublisher,OrderRepository}Adapter.java`<br>`infra/persistence/order/{entity/OrderEntity,repository/OrderJpaRepository}.java` | 封裝 Redisson 與 Spring Data JPA 技術實作，隔離領域與應用層 |

---

## 4. 訂單領域模型與狀態機（Pure Java `Order`）

### 4.1 訂單狀態機流轉

```mermaid
stateDiagram-v2
    [*] --> PENDING_PAYMENT : Order.create() 發布 OrderCreatedEvent
    PENDING_PAYMENT --> PAID : markAsPaid() 發布 OrderPaidEvent
    PENDING_PAYMENT --> CANCELLED : cancel() 發布 OrderCancelledEvent
    PAID --> PAID : markAsPaid() / cancel() -> 拋出 InvalidOrderStateException
    CANCELLED --> CANCELLED : markAsPaid() -> 拋出 InvalidOrderStateException
```

### 4.2 MySQL 資料表結構（`flash_sale_orders`）

對應持久化實體 `OrderEntity`：

| 欄位名稱 | SQL 型別 | 約束 | 說明 |
| :--- | :--- | :--- | :--- |
| `id` | `BIGINT` | `PK, AUTO_INCREMENT` | 資料庫代理主鍵（Surrogate Key） |
| `order_id` | `VARCHAR(32)` | `NOT NULL, UNIQUE` | 業務訂單編號（如 `ORD-A1B2C3D4`） |
| `source_event_id` | `BINARY(16)` | `NOT NULL, UNIQUE` | 來源 Stream 事件 UUID（消費冪等最終防線） |
| `user_id` | `VARCHAR(64)` | `NOT NULL` | 購買者使用者 ID |
| `product_id` | `VARCHAR(64)` | `NOT NULL` | 購買商品業務 ID |
| `status` | `ENUM / VARCHAR(32)` | `NOT NULL` | `PENDING_PAYMENT` / `PAID` / `CANCELLED` |
| `created_at` | `DATETIME(6)` | `NOT NULL` | 建立時間（UTC） |

---

## 5. 全鏈路 Redis Key 規劃

| Key 格式 | 資料結構 | 讀寫時機 | TTL 策略 |
| :--- | :---: | :--- | :--- |
| `ratelimit:api:purchase:{userId}` | `RRateLimiter` | 每次請求進 AOP 限流 | `interval × 5`（預設 5 秒自動回收） |
| `lock:purchase:{userId}` | `RLock` | 搶購臨界區互斥 | `waitTime = 2s`, `leaseTime = 5s`（`finally` 主動釋放） |
| `user:purchased:{productId}:{userId}` | `RBucket<Boolean>` | 扣庫存成功後寫入 | `24 小時` |
| `inventory:{productId}` | `RAtomicLong` | 商品建立／預熱寫入，搶購時 `DECR` | 無過期（動靜分離動態庫存鍵） |
| `stream:outbound:orders` | `RStream` | 搶購成功 `XADD`，背景 `XREADGROUP` | 近似修剪 `MAXLEN ~ 10000` |
| `stream:dlq:orders` | `RStream` | 重試超過 `maxRetries` 轉發寫入 | 近似修剪 `MAXLEN ~ 10000` |

---

## 6. 異常與邊界情境處理矩陣

| 情境 | 觸發條件 | 系統處理方式 | 對外回應 / 最終狀態 |
| :--- | :--- | :--- | :--- |
| **參數缺漏或空白** | `userId` 或 `productId` 違反 `@NotBlank` | `GlobalExceptionHandler` 攔截 `MethodArgumentNotValidException` | `HTTP 400 Bad Request` |
| **單人高頻連點（1 秒內）** | 超過 `@FlashSaleRateLimit` 1 次 / 秒 | `RateLimitAspect` 拋出 `RateLimitExceededException` | `HTTP 429 Too Many Requests`（Fast Fail） |
| **限流後重複購買** | `user:purchased:{prod}:{user}` 已存在 | 鎖內檢核直接返回，不扣庫存、不發事件 | `HTTP 200`（`無法重複購買`） |
| **商品售完或未預熱** | `RAtomicLong.decrementAndGet() < 0` | 直接返回售完；不寫入已購買標記、不發事件；查詢端將負數正規化為 `0` | `HTTP 200`（`商品已售完`） |
| **分散式鎖等待逾時** | 同一 `userId` 鎖競爭超過 2 秒 | `DistributedLockerAdapter` 拋出 `RuntimeException` | `HTTP 500`（前端提示系統繁忙稍後重試） |
| **消費端寫入 DB 失敗或當機** | `@Transactional` 異常回滾，未呼叫 `XACK` | 訊息留存 PEL → 由 BL-01 啟動恢復或 BL-02 逾時搶佔自動重試 | 恢復成功後落庫並 `XACK` |
| **DB 已落庫但 ACK 前當機** | 搶佔重試再次送達同 `eventId` | `OrderApplicationService` 依 `existsBySourceEventId` 幽靈處理返回 | 不重複建單，順利 `XACK` 清空 PEL |
| **永久損毀毒藥訊息** | 反序列化失敗或缺少必填欄位，重試達 `maxRetries` | BL-03 轉發至 `stream:dlq:orders` 並 `XACK` 原訊息 + `ERROR` 告警 | PEL 歸零，待維運人工排查 DLQ |

---

## 7. 已知 MVP 邊界與進階演進方向

1. **扣庫存與發佈事件間的極端崩潰空窗**：目前 `decrement(inventoryKey)`、`setValue(userPurchasedKey)` 與 `streamPublisher.publish()` 分屬三次獨立 Redis 呼叫；若未來追求極致原子性與 5,000+ TPS 吞吐，可將三步合併為單一 **Redis Lua Script** 執行。
2. **訂單編號產生策略**：目前 `OrderId.generate()` 採用 `ORD-` + UUID 前 8 碼；大型生產環境可替換為 Snowflake / ULID 以兼顧時間有序性與 B+Tree 索引寫入效能。
3. **付款超時自動釋放庫存**：目前訂單建立後維持 `PENDING_PAYMENT` 狀態；後續可搭配延遲佇列（如 Redisson `RDelayedQueue`）在逾時未付款時呼叫 `order.cancel()` 並安全補回 Redis 庫存。

---

## 8. 對應測試文件與實測基準

- **API 功能與併發測試**：[flash-sale-api-test-plan.md](../testing/flash-sale-api-test-plan.md)
- **限流與防連點專題**：[rate-limit-and-anti-duplicate-test-plan.md](../testing/rate-limit-and-anti-duplicate-test-plan.md)
- **10,000 搶 100 極限壓測專題**：[stress-testing-10k-flash-sale.md](../testing/stress-testing-10k-flash-sale.md)（實測吞吐 `930.5 req/s` JUnit / `868.2 req/s` HTTP，精準 100 成功、0 超賣、MySQL 100 筆落庫）
- **Stream 三層補償與 DLQ 測試**：[redis-stream-recovery-dlq-test-plan.md](../testing/redis-stream-recovery-dlq-test-plan.md)
