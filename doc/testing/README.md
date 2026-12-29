# Redis MVP 測試文件總覽索引

本目錄依**核心高併發場景**與 **Controller API 規格**拆分為獨立測試文件，方便依需求單獨查閱、執行或複用。

---

## 1. 核心場景獨立測試文件（依主題分類）

| 測試專題文件 | 核心驗證機制 | 對應自動化腳本 / JUnit |
| :--- | :--- | :--- |
| [stress-testing-10k-flash-sale.md](stress-testing-10k-flash-sale.md) | **10,000 人搶 100 件高併發極限壓測**（TPS、P50/P95/P99、0 超賣、MySQL 落庫） | `scripts/stress-test-10k-flash-sale.ps1`<br>`FlashSaleStressIntegrationTest` (`-Pstress`) |
| [rate-limit-and-anti-duplicate-test-plan.md](rate-limit-and-anti-duplicate-test-plan.md) | **AOP 令牌桶限流（429）、分散式鎖防連點、Watchdog 續期與防重購買** | `scripts/run-flash-sale-tests.ps1`<br>`TokenBucketRateLimiterTest` / `DistributedLockerTest` |
| [cache-protection-test-plan.md](cache-protection-test-plan.md) | **旁路緩存三大防護：防擊穿（50 併發 DCL）、防穿透（空值哨兵）、防雪崩（TTL Jitter）** | `scripts/run-product-cache-aside-tests.ps1`<br>`ProductCacheAsideIntegrationTest` |
| [static-dynamic-separation-test-plan.md](static-dynamic-separation-test-plan.md) | **動靜分離與一致性**（秒殺不影響靜態快取、更新不動庫存、負數歸零、顯式預熱） | `scripts/run-product-cache-aside-tests.ps1`<br>`ProductCacheAsideIntegrationTest` |
| [async-stream-order-persistence-test-plan.md](async-stream-order-persistence-test-plan.md) | **Redis Stream 非同步削峰落庫、Consumer Group 手動 ACK 與消費冪等防重** | `RedissonStreamPublisherTest`<br>`FlashSaleConcurrencyIntegrationTest` |
| [redis-stream-recovery-dlq-test-plan.md](redis-stream-recovery-dlq-test-plan.md) | **Redis Stream 三層重試、PEL 啟動恢復（`0-0`）、跨實例搶佔與死信佇列（DLQ）** | `scripts/run-stream-recovery-dlq-tests.ps1`<br>`FlashSaleOrderConsumerRecoveryUnitTest` / `IntegrationTest` |

---

## 2. Controller API 完整規格測試文件

| API 文件 | 涵蓋端點 | 對應執行腳本 |
| :--- | :--- | :--- |
| [flash-sale-api-test-plan.md](flash-sale-api-test-plan.md) | `POST /api/v1/flash-sales/purchase` | `scripts/run-flash-sale-tests.ps1` / `.sh` |
| [product-cache-aside-api-test-plan.md](product-cache-aside-api-test-plan.md) | `POST / GET / PUT /api/v1/products`、`/stock`、`/stock/warmup` | `scripts/run-product-cache-aside-tests.ps1` / `.sh` |

---

## 3. 實測報告

- [2026-12-29-test-report.md](report/2026-12-29-test-report.md)：全功能與 10,000 搶 100 雙模式實測數據報告

---

## 4. 快速執行指令速查

```powershell
# 日常完整單元與整合測試（自動排除 @Tag("stress")）
.\mvnw.cmd test

# 執行 10,000 搶 100 JUnit Virtual Threads 壓測
.\mvnw.cmd test -Pstress "-Dtest=FlashSaleStressIntegrationTest"

# 執行 10,000 搶 100 真實 HTTP 壓測（需先啟動應用）
.\doc\testing\scripts\stress-test-10k-flash-sale.ps1

# 執行 Flash Sale / Product API 功能與併發測試腳本
.\doc\testing\scripts\run-flash-sale-tests.ps1
.\doc\testing\scripts\run-product-cache-aside-tests.ps1

# 執行 Redis Stream 三層重試與 DLQ 測試腳本（unit / integration / live）
.\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode unit
```
