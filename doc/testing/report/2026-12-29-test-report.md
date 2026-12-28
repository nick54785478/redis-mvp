# Redis MVP 綜合測試與高併發壓測報告

- **測試日期**：2026-12-29
- **專案名稱**：`redis-mvp`（`watch-dog-module` / `0.0.1-SNAPSHOT`）
- **測試範圍**：
  1. 秒殺搶購 API 功能、限流、防連點與防超賣（`FlashSaleController`）
  2. 商品動靜分離與旁路緩存（`ProductController`：Cache-Aside + DCL + 空值哨兵 + TTL Jitter）
  3. 領域單元測試與實機 MySQL 整合測試
  4. **10,000 人搶 100 件**極限壓力測試（JUnit Virtual Threads + 真實 HTTP 雙模式）

---

## 1. 測試環境規格

| 項目 | 規格 / 配置 |
| :--- | :--- |
| **OS** | Windows |
| **Runtime / JDK** | Temurin Java 22.0.2（編譯目標 Java 21） |
| **Framework** | Spring Boot 4.1.0、Hibernate ORM 7.4.1 |
| **Redis Client** | Redisson 4.3.0（連線 `localhost:6379`） |
| **Database** | MySQL 8.0.40（開發庫 `redis_flash_sale`、測試隔離庫 `redis_flash_sale_test`） |
| **Web Server** | Embedded Apache Tomcat 11.0.22（預設 `threads.max=200`） |

---

## 2. 測試結果總覽

| 測試套件 | 測試方式 | 執行數 | 通過 | 失敗 | 狀態 |
| :--- | :--- | :---: | :---: | :---: | :---: |
| **Flash Sale API 功能與併發**（TC-01 ~ TC-07） | PowerShell HTTP 腳本 | 10 | 10 | 0 | **PASS** |
| **Flash Sale 單點連點壓測**（TC-06 專項） | PowerShell 50 併發 | 5 | 5 | 0 | **PASS** |
| **Product 動靜分離與旁路緩存 API**（PTC-01 ~ PTC-09） | PowerShell HTTP 腳本 | 12 | 12 | 0 | **PASS** |
| **Product 領域單元測試**（`ProductDomainTest`） | JUnit 5 | 3 | 3 | 0 | **PASS** |
| **Product 旁路緩存整合測試**（`ProductCacheAsideIntegrationTest`） | SpringBootTest + MySQL + Redis | 7 | 7 | 0 | **PASS** |
| **Redis Stream 發佈測試**（`RedissonStreamPublisherTest`） | SpringBootTest + Redis | 2 | 2 | 0 | **PASS** |
| **10,000 搶 100 壓測（JUnit）**（`FlashSaleStressIntegrationTest`） | Virtual Threads（併發 200） | 1 | 1 | 0 | **PASS** |
| **10,000 搶 100 壓測（HTTP）**（`stress-test-10k-flash-sale.ps1`） | C# HttpClient（併發 200） | 1 | 1 | 0 | **PASS** |

---

## 3. 分項詳細實測結果

### 3.1 Flash Sale 秒殺 API 測試（TC-01 ~ TC-07）
- **測試腳本**：[run-flash-sale-tests.ps1](../scripts/run-flash-sale-tests.ps1)
- **結果**：**10 / 10 PASS**

| 案例編號 | 測試情境 | 實測結果 | 狀態 |
| :--- | :--- | :--- | :---: |
| **TC-01** | 正常首次搶購 | `HTTP 200`：`搶購成功！系統處理中，請稍後至訂單中心查看付款資訊。` | PASS |
| **TC-02** | 等待限流視窗後重複購買 | `HTTP 200`：`您已經搶購過此商品，無法重複購買！` | PASS |
| **TC-03** | 1 秒內連點觸發 AOP 限流 | 第 1 次 `200 OK`；第 2 次 `429 Too Many Requests`（`系統目前擁擠，請稍後再試！`） | PASS |
| **TC-04** | 商品庫存為 0 售完 | `HTTP 200`：`很抱歉，商品已售完！` | PASS |
| **TC-05** | Bean Validation 參數錯誤（a/b/c） | 均回傳 `400 Bad Request`（`Validation Failed`），欄位訊息精準符合 `@NotBlank` | PASS |
| **TC-06** | 單一使用者 50 併發連點壓測 | 精準 **1 次成功**、**49 次 429 限流攔截**、Redis 剩餘庫存 `99`、已購買標記存在（專項耗時 `1,193 ms`） | PASS |
| **TC-07** | 100 位不同使用者搶 10 件庫存 | 精準 **10 人成功**、**90 人售完**、0 超賣 | PASS |

---

### 3.2 Product 動靜分離與旁路緩存 API 測試（PTC-01 ~ PTC-09）
- **測試腳本**：[run-product-cache-aside-tests.ps1](../scripts/run-product-cache-aside-tests.ps1)
- **前置驗證**：`DemoDataInitializer` 啟動自動於 MySQL 建立並預熱 `PROD-APPLE-WATCH`（100）、`PROD-FLASH-LIMITED`（10）、`PROD-SOLD-OUT`（0）。
- **結果**：**12 / 12 PASS**

| 案例編號 | 測試情境 | 實測關鍵數據 | 狀態 |
| :--- | :--- | :--- | :---: |
| **PTC-01** | 建立商品預熱與重複衝突 | 首次 `201 Created`（`availableStock=50`）；重複 `409 Conflict` | PASS |
| **PTC-02** | 旁路緩存讀取與防雪崩 TTL | 雙次查詢 `200 OK`；靜態快取實測 **`TTL = 673 s`**（落在 `600~780 s` 隨機區間） | PASS |
| **PTC-03** | 防快取穿透（空值哨兵） | 查無商品回傳 `404 Not Found`；Redis 寫入空值哨兵 **`TTL = 60 s`** | PASS |
| **PTC-04** | 建立商品清除殘留空值哨兵 | 新建後立即查詢回傳 `200 OK`（`availableStock=20`），未被舊空值快取阻擋 | PASS |
| **PTC-05** | 防快取擊穿（50 併發查詢過期熱點） | **50 / 50** 全數 `200 OK`；對應整合測試以 `@MockitoSpyBean` 驗證 DB 僅回源 **1 次** | PASS |
| **PTC-06** | 動靜分離秒殺扣減 + 負數歸零 | 5 人搶 3 件（3 成功、2 售完）；`/products/{id}` 與 `/stock` 均安全正規化為 `availableStock=0, soldOut=true`，且 `StaticCacheExists=True` | PASS |
| **PTC-07** | 更新靜態資訊不干擾即時庫存 | 消耗 3 件後 `PUT` 改價為 `899.00`：靜態快取淘汰重載生效，動態庫存精準維持 **`7`** | PASS |
| **PTC-08** | 顯式預熱／補貨重置庫存 | 補貨 `stock=30` 後立即回傳 `200 OK`（`availableStock=30, soldOut=false`） | PASS |
| **PTC-09** | 請求參數驗證 | 非法負數與空白欄位回傳 `400 Bad Request`（`Validation Failed`） | PASS |

---

### 3.3 電商秒殺 10,000 人搶 100 件極限壓測報告

#### 壓測參數
- **總搶購人數**：`10,000` 位獨立使用者（不同 `userId`）
- **商品初始庫存**：`100` 件
- **最大併發度**：`200`（對齊 Tomcat 預設執行緒池上限）

#### 效能與準確性對照

| 壓測指標 | JUnit Virtual Threads 壓測<br>（`FlashSaleStressIntegrationTest`） | PowerShell 真實 HTTP 壓測<br>（`stress-test-10k-flash-sale.ps1`） | 驗收標準 |
| :--- | :---: | :---: | :---: |
| **受測商品 ID** | `PROD-STRESS-10K-1798476693966` | `PROD-10K-20261229005703` | — |
| **總請求數** | `10,000` | `10,000` | `10,000` |
| **搶購成功數** | **`100`** | **`100`** | 精準 `100`（0 超賣／0 少賣） |
| **商品已售完數** | **`9,900`** | **`9,900`** | 精準 `9,900` |
| **限流（429）/ 重複** | `0` / `0` | `0` / `0` | `0` |
| **HTTP 錯誤 / 系統異常** | **`0`** | **`0`** | `0` |
| **總耗時** | `10,747 ms` | `11,518 ms` | — |
| **吞吐量（TPS）** | **`930.5 req/s`** | **`868.2 req/s`** | — |
| **平均延遲（Avg）** | `141.6 ms` | `228.1 ms` | — |
| **P50 延遲** | `138 ms` | `225 ms` | — |
| **P95 延遲** | `299 ms` | `351 ms` | — |
| **P99 延遲** | `383 ms` | `426 ms` | — |
| **Max 延遲** | `592 ms` | `565 ms` | — |
| **壓測後動靜查詢** | `availableStock=0, soldOut=true` | `availableStock=0, soldOut=true` | 歸零且 `soldOut=true` |
| **MySQL 非同步落庫** | **`100 筆`**（自動斷言通過） | 已於 `redis_flash_sale` 落庫 | 精準 `100 筆` |

> **效能分析**：
> - 系統在單機本機環境（App + Redis + MySQL 同機運行）下，承受 10,000 筆完整經過 **AOP 限流 → 使用者分散式鎖 → 已購買檢核 → 原子遞減 → Redis Stream 發佈** 鏈路的請求，HTTP 端到端維持 **868.2 req/s**、**P99 = 426 ms** 且 **0 錯誤、0 超賣**。
> - 兩模式耗時差（`10.7s` vs `11.5s`）主要來自 Tomcat HTTP 協定解析、JSON 序列化與網路迴環開銷，核心耗時集中在單筆請求的多次 Redis 往返（限流初始化 + 取令牌 + 加鎖 + 查防重 + 遞減 + 解鎖）。

---

## 4. 測試過程關鍵觀察與實務收穫

1. **Redis Consumer Group 多實例競爭消費特性**：
   - 當本機開發伺服器（`localhost:8080`）與整合測試同時運行並共用同一個 Redis 時，兩者會加入同一個 `order-service-group` 分擔消費 `stream:outbound:orders`，導致測試進程內 DB 只看到部分落庫筆數；執行全量整合測試前應關閉外部開發實例（或為測試配置獨立 Stream Key / Group Name）。
2. **啟動期極端併發與空值哨兵時序**：
   - 若外部流量在 Tomcat 開埠後、`DemoDataInitializer` 交易提交前的毫秒級空窗打入 `GET /products/{id}`，可能將尚未提交的商品誤寫入 60 秒空值哨兵；生產環境應配合 Readiness Probe（待初始化完成才對外導流）。
3. **Spring Boot 配置檔優先權（`.properties` > `.yml`）**：
   - 已將測試配置統一改為 `src/test/resources/application.properties`（指向 `redis_flash_sale_test`），避免主目錄 `application.properties` 覆蓋測試 `application.yml` 造成 Dialect 衝突。

---

## 5. 後續優化建議

- **Redis Stream 可靠性強化**：依 [backlog.md](../../backlog.md) 實作三層重試與死信佇列（`BL-01` 啟動恢復 `0-0`、`BL-02` `XAUTOCLAIM` 逾時認領、`BL-03` 死信佇列 `stream:dlq:orders`）。
- **萬級吞吐量進一步優化（若需衝刺 5,000+ TPS）**：
  - 將秒殺核心的「防重檢查 + 庫存原子遞減 + 寫入防重標記 + `XADD`」收斂為單一 **Redis Lua Script**，把單筆請求的 Redis 網路往返（RTT）從 6~7 次降至 1~2 次。
  - 在 `application.properties` 依目標負載調校 `server.tomcat.threads.max` 與 Redisson 連線池大小。
