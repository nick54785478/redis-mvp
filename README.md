# Flash Sale System（高併發秒殺與快取防護模組 — Redis MVP）

> **快速閱讀導覽**：本文件分為兩大部分，請依你的角色直接跳轉：
> - **專案經理 / 產品 / 非技術夥伴** → 請看 [第一部分：專案概覽與商業價值（非技術視角）](#第一部分專案概覽與商業價值非技術視角)
> - **工程師 / 架構師 / QA** → 請看 [第二部分：技術架構、快速啟動與文件索引（技術視角）](#第二部分技術架構快速啟動與文件索引技術視角)
> - **直接找特定文件或腳本** → 請看 [完整文件索引中心](#完整文件索引中心)

---

# 第一部分：專案概覽與商業價值（非技術視角）

## 這個專案在做什麼？
本專案是一套專為**大型促銷／限量搶購活動**（如雙 11 秒殺、限量聯名商品開賣）打造的後端核心防護模組。當活動開跑瞬間湧入上萬名消費者同時搶購少數商品時，系統能確保**網站不當機、庫存不超賣、黃牛刷不到重複訂單、訂單不漏單**。

## 解決了哪 4 大電商營運痛點？

| 常見營運事故 | 如果沒有防護會怎樣？ | 本系統的解決方式與保障 |
| :--- | :--- | :--- |
| **1. 黃牛外掛狂點搶貨** | 單一機器人帳號 1 秒送出幾十筆請求，包辦庫存或重複下單 | **流量限速 + 單人鎖定 + 24 小時限購**：同帳號每秒最多 1 次請求，且搶到後無法重複下單，超速直接攔截 |
| **2. 限量商品賣超（超賣）** | 只有 100 件商品卻賣出 120 張單，面臨客訴與賠款風險 | **記憶體精準扣減**：所有庫存扣減在高速記憶體內排隊逐筆扣除，保證賣出數量絕不超過設定庫存 |
| **3. 開賣瞬間資料庫崩潰** | 上萬人同時寫入訂單把資料庫拖垮，連帶拖累全站服務 | **先搶名額、後台平穩建單（削峰填谷）**：前台毫秒級通知搶購結果，後台依資料庫承受速度平穩寫入訂單 |
| **4. 活動前狂刷商品頁卡頓** | 幾萬人不斷重整看商品資訊，把資料庫查到當機 | **商品資訊高速快取 + 動靜分離**：商品介紹與即時剩餘數量分開存放，狂刷頁面與狂扣庫存互不干擾 |

## 一分鐘看懂搶購體驗與故障自癒
1. **看商品頁**：商品文案從高速快取秒開，剩餘庫存即時顯示；賣完時安全顯示「已售完（0 件）」。
2. **按下搶購**：先擋外掛連點 → 確認沒買過 → 精準扣減 1 件名額 → 立刻回應「搶購成功！系統處理中」。
3. **後台建立訂單**：背景專職人員將成功名額寫入正式資料庫（MySQL），並保證同一筆搶購絕不重複建單。
4. **伺服器意外當機也不掉單**：若某台伺服器寫到一半斷電，重啟會自動接回沒做完的單；若機器永久故障，其他存活伺服器會在 30 秒後主動接手補建；若遇到損毀異常資料，重試 3 次失敗後會自動送進「異常專屬區」並發告警通知維運人員，絕不卡死正常訂單。

## 已驗證的實測成果（里程碑摘要）
- **10,000 人搶 100 件極限壓測通過**：不到 **12 秒**消化 10,000 筆真實請求（**868 req/s**），**精準 100 人成功、9,900 人提示已售完、0 超賣、0 系統錯誤**，MySQL 正式落庫精準 100 筆（詳見 [2026-12-29 實測報告](doc/testing/report/2026-12-29-test-report.md)）。
- **核心可靠性 Backlog 全部交付**：啟動恢復、跨機器接手補單與異常死信告警已全數完成（詳見 [專案待辦清單 Backlog](doc/backlog.md)）。

---

# 第二部分：技術架構、快速啟動與文件索引（技術視角）

## 技術棧與架構分層
- **核心技術**：Java 21（執行於 JDK 22）、Spring Boot 4.1.0、Redisson 4.3.0、Spring Data JPA / Hibernate 7.4、MySQL 8
- **架構風格**：**Pure Java DDD**（`domain/` 零 Spring / JPA / Lombok 依賴，依 Aggregate 垂直切片）+ **Hexagonal Architecture（Ports & Adapters）** + **CQRS**

```text
com.example.demo
├── domain                          # Pure Java 領域層（order / product 垂直切片）
├── application                     # CQRS 應用層（contract / exception / port / assembler / service）
├── infra                           # 基礎設施層（persistence/{order,product} / adapter / annotation）
├── iface                           # 表現層（rest / resource / assembler / aspect / event / exception）
└── config                          # 全局配置（Jackson、OrderStreamProperties、DemoDataInitializer）
```

### 核心組件與讀寫雙側模式
- **Redis Outbound Ports**：`CacheStateManagerPort`（`RBucket` / `RList` / `RAtomicLong`）、`DistributedLockerPort`（固定租約 + Watchdog 自動續期）、`RateLimiterPort`（Token Bucket + `@FlashSaleRateLimit` SpEL AOP）、`StreamEventPublisherPort`（`XADD` + `MAXLEN ~`）
- **寫入側（Write-Behind + 三層可靠消費）**：`FlashSaleApplicationService`（限流 → 鎖 → 防重 → `DECR` → Stream）+ `FlashSaleOrderConsumer`（常駐長輪詢 Worker `order-stream-consumer` + 異常補償排程 `order-stream-recovery` + 死信佇列 `stream:dlq:orders`）+ `OrderApplicationService`（`sourceEventId` 雙重冪等）
- **讀取側（Cache-Aside + 動靜分離）**：`ProductQueryService`（`cache:product:detail:{id}` + DCL 防擊穿 + 空值哨兵防穿透 + `600~780s` TTL Jitter 防雪崩；動態庫存獨立讀取 `inventory:{id}` 並將負數正規化為 `0`）+ `ProductCommandService`（`afterCommit` 淘汰快取與顯式預熱）

## REST API 端點速查

| Method | Endpoint | 用途 |
| :---: | :--- | :--- |
| `POST` | `/api/v1/flash-sales/purchase` | 發起秒殺搶購 |
| `POST` | `/api/v1/products` | 建立商品並自動預熱 Redis 初始庫存（同時清除空值哨兵） |
| `GET` | `/api/v1/products/{productId}` | 動靜組裝查詢商品詳情與即時剩餘庫存 |
| `PUT` | `/api/v1/products/{productId}` | 更新商品靜態資訊（`afterCommit` 僅刪靜態快取，不動即時庫存） |
| `GET` | `/api/v1/products/{productId}/stock` | 動靜分離純動態即時庫存查詢 |
| `POST` | `/api/v1/products/{productId}/stock/warmup` | 顯式預熱或補貨重置 Redis 即時庫存 |

## 快速啟動與常用測試指令

### 1. 環境前置
- **Redis**：`localhost:6379`（密碼 `0935`）
- **MySQL 8**：`localhost:3306`（帳號／密碼：`root` / `root`，啟動自動建庫 `redis_flash_sale`；測試自動使用隔離庫 `redis_flash_sale_test`）

### 2. 啟動應用
```powershell
.\mvnw.cmd spring-boot:run
```
> 啟動後 `DemoDataInitializer`（`app.seed.enabled=true`）會自動預載並預熱 3 筆示範商品：`PROD-APPLE-WATCH`（庫存 100）、`PROD-FLASH-LIMITED`（庫存 10）、`PROD-SOLD-OUT`（庫存 0）。

### 3. 執行測試與壓測
```powershell
# 純單元測試（免 MySQL / Redis，約 5 秒完成）
.\mvnw.cmd test "-Dtest=OrderDomainTest,ProductDomainTest,FlashSaleOrderConsumerRecoveryUnitTest"

# 日常完整整合測試（自動排除 @Tag("stress")）
.\mvnw.cmd test

# 10,000 搶 100 極限壓測 — JUnit Virtual Threads（含 MySQL 落庫 100 筆自動斷言）
.\mvnw.cmd test -Pstress "-Dtest=FlashSaleStressIntegrationTest"

# 10,000 搶 100 極限壓測 — PowerShell 真實 HTTP（需先啟動應用）
.\doc\testing\scripts\stress-test-10k-flash-sale.ps1
```

---

## 完整文件索引中心

### 1. 系統設計文件（`doc/design/`）
| 文件 | 說明 |
| :--- | :--- |
| [秒殺搶購與非同步建單全鏈路設計](doc/design/flash-sale-order-flow-design.md) | 同步熱路徑 vs 非同步削峰路徑雙流程圖、端到端時序圖、Order 狀態機與異常處理矩陣 |
| [Product 動靜分離與旁路緩存設計](doc/design/product-cache-aside-design.md) | 動靜分離四大鐵律、Cache-Aside + DCL + 空值哨兵 + TTL Jitter 與 API 契約 |
| [Redis Stream 三層補償與 DLQ 設計](doc/design/redis-stream-recovery-dlq-design.md) | PEL 概念、三種故障劇本、BL-01/02/03 補償時序圖、死信欄位規格與優雅停機 |

### 2. 核心知識筆記（`doc/knowledge/`）
| 文件 | 說明 |
| :--- | :--- |
| [旁路緩存模式（Cache-Aside Pattern）](doc/knowledge/cache-aside-pattern.md) | 讀寫順序辨析、與 Write-Behind 對照、穿透／擊穿／雪崩解法與適用場景 |
| [Redis Stream 事件發佈與消費機制](doc/knowledge/redis-stream-event-publishing.md) | Pull vs Push 歸屬、三環節訊息丟失風險拆解、PEL 重試與 Kafka/RabbitMQ 選型對照 |

### 3. 測試規劃、腳本與實測報告（`doc/testing/`）
| 類別 | 文件 / 腳本 | 說明 |
| :--- | :--- | :--- |
| **總覽索引** | [doc/testing/README.md](doc/testing/README.md) | 全站測試文件、JUnit 測試類別與快速執行指令入口 |
| **高併發壓測** | [stress-testing-10k-flash-sale.md](doc/testing/stress-testing-10k-flash-sale.md) | 10,000 搶 100 壓測規格、Baseline 數據與調校方向（對應 [stress-test-10k-flash-sale.ps1](doc/testing/scripts/stress-test-10k-flash-sale.ps1)） |
| **專題測試** | [rate-limit-and-anti-duplicate-test-plan.md](doc/testing/rate-limit-and-anti-duplicate-test-plan.md) | AOP 令牌桶限流（429）、防連點、24h 防重與 Watchdog 長任務續期 |
| **專題測試** | [cache-protection-test-plan.md](doc/testing/cache-protection-test-plan.md) | 快取防擊穿（50 併發 DCL）、防穿透（空值哨兵）、防雪崩（隨機 TTL） |
| **專題測試** | [static-dynamic-separation-test-plan.md](doc/testing/static-dynamic-separation-test-plan.md) | 秒殺扣減不失效靜態快取、更新不干擾即時庫存、負數歸零與顯式預熱 |
| **專題測試** | [async-stream-order-persistence-test-plan.md](doc/testing/async-stream-order-persistence-test-plan.md) | Redis Stream 削峰落庫、手動 `XACK` 與消費冪等驗證 |
| **專題測試** | [redis-stream-recovery-dlq-test-plan.md](doc/testing/redis-stream-recovery-dlq-test-plan.md) | 三層補償與 DLQ 測試（對應 [run-stream-recovery-dlq-tests.ps1](doc/testing/scripts/run-stream-recovery-dlq-tests.ps1) / [.sh](doc/testing/scripts/run-stream-recovery-dlq-tests.sh)） |
| **API 規格** | [flash-sale-api-test-plan.md](doc/testing/flash-sale-api-test-plan.md) / [product-cache-aside-api-test-plan.md](doc/testing/product-cache-aside-api-test-plan.md) | Controller 完整 Request/Response 規格（對應 [run-flash-sale-tests.ps1](doc/testing/scripts/run-flash-sale-tests.ps1) / [run-product-cache-aside-tests.ps1](doc/testing/scripts/run-product-cache-aside-tests.ps1)） |
| **實測報告** | [2026-12-29-test-report.md](doc/testing/report/2026-12-29-test-report.md) | 全功能與 10,000 搶 100 雙模式實測數據報告 |

### 4. 專案演進與規範
- [專案待辦清單（Backlog）](doc/backlog.md)：工程強化項目追蹤（BL-01 ~ BL-03 已完成）
- [工作區開發規範（AGENTS.md）](.agnents/AGENTS.md)：DDD、六角架構、10 大命名與 BDD 測試規範
