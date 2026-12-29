# Redis 實作 MVP 範例：Flash Sale System（高併發秒殺、動靜分離與可靠事件串流系統）

本專案是以 **Spring Boot 4.1 + Java 21 + Redisson 4.3 + MySQL 8** 建構的 Redis 實務參考模組，完整示範高併發系統的**寫入側削峰防超賣（Write-Behind）**、**讀取側旁路緩存與動靜分離（Cache-Aside）**，以及 **Redis Stream 三層 PEL 補償重試與死信佇列（DLQ）**。

---

## 1. 後端架構（Pure Java DDD & 六角型架構）

本專案嚴格遵循 **Domain-Driven Design（純 Java 領域層，零 Spring / JPA / Lombok 依賴）**、**Clean / Hexagonal Architecture（Ports & Adapters）** 與 **CQRS** 讀寫分離：

```text
com.example.demo
├── domain                          # Pure Java 領域層（依 Aggregate 垂直切片）
│   ├── order                       # aggregate/{root,vo}, event, exception
│   └── product                     # aggregate/{root,vo}, event, exception
├── application                     # 應用層（CQRS UseCase 編排）
│   ├── contract/{command,query,dto,event}
│   ├── exception                   # RateLimitExceededException
│   ├── port/{in,out}               # Inbound UseCases & Outbound Ports
│   ├── assembler                   # ProductDtoAssembler
│   └── service                     # FlashSale / Order / Product Command & Query Services
├── infra                           # 基礎設施層（Outbound Adapters）
│   ├── persistence/{order,product}/{entity,repository}
│   ├── adapter                     # Cache / Lock / RateLimiter / Stream / Repository Adapters
│   └── annotation                  # @FlashSaleRateLimit
├── iface                           # 表現層（Inbound Adapters）
│   ├── rest                        # FlashSaleController, ProductController
│   ├── resource/{in,out}           # Pure Data Carrier Request/Response Resources
│   ├── assembler                   # ProductResourceAssembler
│   ├── aspect                      # RateLimitAspect (SpEL 動態限流)
│   ├── event                       # FlashSaleOrderConsumer (三層補償 + DLQ)
│   └── exception                   # GlobalExceptionHandler (400 / 404 / 409 / 429 / 500)
└── config                          # 全局組裝配置（Jackson、OrderStreamProperties、DemoDataInitializer）
```

### 核心 Redis Ports & Adapters

| Outbound Port | Adapter 實作 | 核心能力 |
| :--- | :--- | :--- |
| **CacheStateManagerPort** | `CacheStateManagerAdapter` | 隔離底層快取實作，提供 `RBucket`、`RList`、`RAtomicLong`（`initAtomicLong` / `getAtomicLong` / `decrement`） |
| **DistributedLockerPort** | `DistributedLockerAdapter` | 基於 Redisson `RLock`，支援固定租約鎖與 **Watchdog 自動續期**長任務鎖 |
| **RateLimiterPort** | `RateLimiterAdapter` | 基於 `RRateLimiter`（Token Bucket），搭配 `@FlashSaleRateLimit` + SpEL 實作宣告式限流 |
| **StreamEventPublisherPort** | `RedissonStreamPublisherAdapter` | 發佈領域事件至 Redis Stream（支援 `MAXLEN ~` 近似修剪防止記憶體溢位） |

---

## 2. 讀寫雙側核心防護機制

### 寫入側：秒殺搶購四層防護 + Stream 三層可靠消費
1. **宣告式 AOP 限流（Fast Fail）**：透過 `@FlashSaleRateLimit` + SpEL 針對 `userId` 限流（預設 1 次 / 秒），過載直接攔截回傳 `HTTP 429`。
2. **分散式鎖防連點 + 24 小時防重**：鎖定 `lock:purchase:{userId}` 並檢查 `user:purchased:{productId}:{userId}`，防止黃牛外掛連點重複下單。
3. **原子遞減防超賣**：直接透過 Redis `RAtomicLong.decrementAndGet()` 執行單執行緒原子扣減，杜絕高併發超賣。
4. **Redis Stream 非同步削峰落庫 + 三層補償與死信（DLQ）**：
   - **第一層（啟動恢復 `0-0`）**：採固定可預測 `consumerName`，重啟時先掃描並恢復自身未 ACK 的 PEL 訊息。
   - **第二層（跨實例逾時搶佔）**：背景排程定期透過 `XPENDING` + `XCLAIM` 搶佔故障實例逾時訊息，搭配 `OrderApplicationService`（`sourceEventId` 資料庫 `UNIQUE` 索引）實現冪等落庫。
   - **第三層（死信佇列 DLQ）**：超過 `max-retries` 上限之毒藥訊息自動轉發至 `stream:dlq:orders` 並 `XACK` 清除原 PEL。

### 讀取側：Product 旁路緩存（Cache-Aside）與動靜分離
- **動靜分離**：商品靜態主檔存放於 `cache:product:detail:{productId}`；高頻變動的即時庫存獨立存放於 `inventory:{productId}`。秒殺扣減絕不淘汰靜態快取，更新靜態文案也絕不覆寫進行中庫存，且負數庫存查詢自動安全歸零。
- **防快取擊穿（DCL）**：熱點快取過期瞬間透過 `DistributedLockerPort` 雙重檢查鎖僅放行 1 個執行緒回源 MySQL。
- **防快取穿透（空值哨兵）**：查無商品時寫入 60 秒 TTL 的 `ProductCacheSnapshot(missing = true)` 哨兵；建立同 ID 商品時於 `afterCommit` 主動清除。
- **防快取雪崩（TTL Jitter）**：有效商品快取採用 `600s + random(0~180s)` 隨機過期時間。

---

## 3. REST API 一覽

| Method | Endpoint | 說明 |
| :---: | :--- | :--- |
| `POST` | `/api/v1/flash-sales/purchase` | 發起限量商品秒殺搶購 |
| `POST` | `/api/v1/products` | 建立商品主檔、清除空值哨兵並自動預熱 Redis 初始庫存 |
| `GET` | `/api/v1/products/{productId}` | 動靜組裝查詢商品詳情（靜態 Cache-Aside + 即時庫存） |
| `PUT` | `/api/v1/products/{productId}` | 更新靜態商品資訊（`afterCommit` 僅淘汰靜態快取） |
| `GET` | `/api/v1/products/{productId}/stock` | 動靜分離純動態即時庫存查詢 |
| `POST` | `/api/v1/products/{productId}/stock/warmup` | 顯式預熱／補貨重置 Redis 即時庫存 |

---

## 4. 快速啟動

### 前置服務
- **Redis**：`localhost:6379`（預設密碼 `0935`）
- **MySQL 8**：`localhost:3306`（帳號／密碼：`root` / `root`，啟動自動建立 `redis_flash_sale`；測試環境自動隔離使用 `redis_flash_sale_test`）

### 啟動應用
```powershell
.\mvnw.cmd spring-boot:run
```
啟動後 `DemoDataInitializer`（由 `app.seed.enabled=true` 控制）會自動於 MySQL 建立並於 Redis 預熱 3 筆示範商品：
- `PROD-APPLE-WATCH`（初始庫存 `100`）
- `PROD-FLASH-LIMITED`（初始庫存 `10`）
- `PROD-SOLD-OUT`（初始庫存 `0`）

---

## 5. 測試體系與 10,000 搶 100 壓測基準

### JUnit 測試套件
- **純領域／邏輯單元測試（免外部依賴）**：`OrderDomainTest`、`ProductDomainTest`、`FlashSaleOrderConsumerRecoveryUnitTest`
- **Redis / MySQL 整合測試**：`CacheStateManagerTest`、`TokenBucketRateLimiterTest`、`DistributedLockerTest`、`RedissonStreamPublisherTest`、`ProductCacheAsideIntegrationTest`、`FlashSaleConcurrencyIntegrationTest`、`FlashSaleOrderConsumerRecoveryIntegrationTest`
- **萬人秒殺極限壓測（`@Tag("stress")`，日常 `mvn test` 預設排除）**：`FlashSaleStressIntegrationTest`

### 10,000 人搶 100 件實測基準（併發度 = 200，0 超賣 / 0 異常）

| 壓測模式 | 總請求 | 成功 / 售完 | 吞吐量（TPS） | 延遲（Avg / P50 / P95 / P99） | MySQL 落庫 |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **JUnit Virtual Threads** | `10,000` | `100` / `9,900` | **`930.5 req/s`** | `141.6 / 138 / 299 / 383 ms` | 精準 `100` 筆 |
| **PowerShell 真實 HTTP** | `10,000` | `100` / `9,900` | **`868.2 req/s`** | `228.1 / 225 / 351 / 426 ms` | 精準 `100` 筆 |

### 常用測試指令
```powershell
# 純單元測試（不需 MySQL / Redis）
.\mvnw.cmd test "-Dtest=OrderDomainTest,ProductDomainTest,FlashSaleOrderConsumerRecoveryUnitTest"

# 日常整合測試（自動排除 @Tag("stress")）
.\mvnw.cmd test

# 執行 10,000 搶 100 JUnit Virtual Threads 壓測
.\mvnw.cmd test -Pstress "-Dtest=FlashSaleStressIntegrationTest"

# 執行 PowerShell 自動化測試與 HTTP 壓測腳本
.\doc\testing\scripts\run-flash-sale-tests.ps1
.\doc\testing\scripts\run-product-cache-aside-tests.ps1
.\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode unit
.\doc\testing\scripts\stress-test-10k-flash-sale.ps1
```

---

## 6. 專案文件導覽

- **知識筆記**：
  - [旁路緩存模式（Cache-Aside Pattern）](doc/knowledge/cache-aside-pattern.md)
  - [Redis Stream 事件發佈、PEL 與重試機制](doc/knowledge/redis-stream-event-publishing.md)
- **設計文件**：
  - [Product 動靜分離與旁路緩存設計](doc/design/product-cache-aside-design.md)
  - [Redis Stream 三層可靠消費、PEL 補償與 DLQ 設計](doc/design/redis-stream-recovery-dlq-design.md)
- **測試文件與實測報告**：
  - [測試文件總覽索引（含高併發壓測、限流、快取防護、動靜分離、Stream 補償專題）](doc/testing/README.md)
  - [2026-12-29 綜合測試與 10,000 搶 100 壓測報告](doc/testing/report/2026-12-29-test-report.md)
- **待辦清單**：
  - [Backlog 演進紀錄](doc/backlog.md)
