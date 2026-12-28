# 旁路緩存模式（Cache-Aside Pattern）知識筆記

## 1. 什麼是旁路緩存模式？

**旁路緩存模式（Cache-Aside Pattern）**，又稱為 **懶加載模式（Lazy Loading）**，是分散式系統中搭配 Redis 與關聯式資料庫（RDBMS）最常見、最通用的快取讀寫架構。

所謂「旁路（Aside）」，代表快取**獨立存在於資料庫旁邊**，快取本身不直接對接資料庫，而是由**應用程式（Application）自行協調快取與資料庫的讀寫順序**。

---

## 2. 標準讀寫流程

### 2.1 讀取流程（Read）

```mermaid
sequenceDiagram
    autonumber
    participant App as Application
    participant Redis as Redis Cache
    participant DB as Database (RDBMS)

    App->>Redis: 1. 查詢快取 GET key
    alt Cache Hit（命中）
        Redis-->>App: 直接回傳快取資料
    else Cache Miss（未命中）
        Redis-->>App: 回傳 null
        App->>DB: 2. 回源查詢資料庫
        DB-->>App: 回傳資料
        App->>Redis: 3. 寫入快取 SET key value EX ttl
        App-->>App: 回傳資料給呼叫端
    end
```

1. 先查詢 Redis 快取。
2. **命中（Cache Hit）**：直接返回結果，完全不存取資料庫。
3. **未命中（Cache Miss）**：回源查詢資料庫，將查到的資料寫回 Redis（**務必設定 TTL**），再回傳給呼叫端。

### 2.2 寫入 / 更新流程（Write）

```mermaid
sequenceDiagram
    autonumber
    participant App as Application
    participant DB as Database (RDBMS)
    participant Redis as Redis Cache

    App->>DB: 1. 更新資料庫 (UPDATE / INSERT)
    DB-->>App: 交易提交成功 (COMMIT)
    App->>Redis: 2. 刪除快取 DEL key (Invalidate)
    Redis-->>App: OK
```

1. **先更新資料庫**（確保資料以 DB 為唯一真相來源 Single Source of Truth）。
2. **再刪除快取（Invalidate）**，讓下一次讀取請求觸發懶加載重建最新資料。

---

## 3. 核心設計辨析：為什麼是「先更 DB，再刪快取」？

### 3.1 為什麼「刪除快取」優於「更新快取」？

| 比較面向 | 更新快取（Update Cache） | 刪除快取（Delete / Invalidate） |
| :--- | :--- | :--- |
| **寫多讀少浪費** | 每次寫入都重新計算／序列化寫入 Redis，即使無人讀取也消耗資源 | 懶加載：有讀取需求時才重建快取 |
| **併發寫入錯亂** | 執行緒 A 更新 DB → 執行緒 B 更新 DB → B 更新快取 → A 更新快取（**舊值覆蓋新值**） | 無論誰先刪誰後刪，快取都會被清空，下次讀取必拿 DB 最新值 |
| **複雜計算成本** | 若快取存的是多表 JOIN / 聚合結果，每次寫入都要重算整份快取 | 僅執行一次 `DEL`，成本極低 |

### 3.2 為什麼「先更 DB、再刪快取」優於「先刪快取、再更 DB」？

- **先刪快取、再更 DB 的風險（高機率髒讀）**：
  1. 執行緒 A 刪除快取。
  2. 執行緒 B 讀取快取（Miss）→ 查 DB 拿到**舊資料** → 寫入快取。
  3. 執行緒 A 完成更新 DB → **快取裡永遠殘留舊資料，直到 TTL 過期**。
- **先更 DB、再刪快取的風險（極低機率髒讀）**：
  僅在「快取剛好失效 → 讀執行緒 A 查到舊 DB 值 → 寫執行緒 B 完成更 DB 且刪快取 → 讀執行緒 A 才把舊值寫回快取」時才可能發生。由於資料庫寫入通常比單純記憶體讀取慢上數個數量級，該條件發生機率極低，且加上 **TTL 兜底** 後影響可控。

> **實務細節（交易邊界）**：若使用 `@Transactional`，應確保**在資料庫交易提交（Commit）之後**才執行刪除快取，避免交易尚未提交時，其他併發讀請求又把未提交前的舊資料載回快取。

---

## 4. 與其他快取模式的對照

| 快取模式 | 協調角色 | 寫入路徑 | 優點 | 缺點 | 本專案對應 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Cache-Aside（旁路緩存）** | 應用程式 | 先更 DB，再刪快取 | 實作彈性高、快取只放熱資料、Redis 故障可降級查 DB | 首次讀取會 Miss；需處理一致性與三大問題 | 適合 **商品詳情查詢（Product）** |
| **Read / Write-Through（讀寫穿透）** | 快取層 / 框架 | 應用程式只打快取，由快取層同步讀寫 DB | 業務程式碼簡潔 | 需額外快取中間件支援，寫入延遲仍受限於 DB | — |
| **Write-Behind（非同步回寫）** | 快取層 / 訊息佇列 | 只寫快取，背景批次或透過 Stream 非同步寫回 DB | 寫入吞吐量極高、削峰填谷 | 資料遺失風險較高、一致性較弱、實作複雜 | 現有 **秒殺搶購（`RAtomicLong` + Redis Stream → MySQL）** |

---

## 5. 旁路緩存的三大經典問題與解法

### 5.1 快取穿透（Cache Penetration）
- **現象**：查詢**資料庫中根本不存在**的資料（例如惡意掃描不存在的 `productId = -1` 或隨機 UUID）。由於每次都 Miss，也不會寫入快取，導致所有請求直接打穿到資料庫。
- **對策**：
  1. **快取空值（Null Object / Sentinel Caching）**：DB 查無資料時，仍在 Redis 寫入一個特殊的空值哨兵標記（例如 `"__NULL__"`），並給予**較短的 TTL**（如 1 ~ 5 分鐘）。若後續新建了該 ID 的資料，需主動刪除空值快取。
  2. **布隆過濾器（Bloom Filter）**：在查詢快取前先判斷 Key 是否可能存在，直接過濾 100% 不存在的請求（適合海量固定資料集）。
  3. **參數合法性校驗**：於 API 入口過濾明顯非法的 ID 格式。

### 5.2 快取擊穿（Cache Breakdown / Hotspot Invalid）
- **現象**：某個**超高併發熱點 Key**（例如秒殺爆款商品）在過期瞬間，成千上萬個併發請求同時發現 Cache Miss，全部湧向資料庫重建快取，瞬間拖垮 DB。
- **對策**：
  1. **互斥鎖 + 雙重檢查鎖（Mutex Double-Check Locking, DCL）**：
     - 發生 Cache Miss 時，僅允許**單一執行緒**獲取該 Key 對應的分散式鎖（如 `lock:cache:product:{id}`）。
     - 拿到鎖後**再次查詢一次快取（Double-Check）**，確認前一個執行緒是否已經完成回源重建；若仍未命中才查 DB 並寫回快取。
     - 適合重視一致性、容許短暫排隊等待的場景。
  2. **邏輯過期（Logical Expiration）**：
     - Redis Key 不設物理 TTL，而是在 Value 內嵌入 `expireAt` 時間戳；發現邏輯過期時先直接回傳舊資料，同時背景非同步拿鎖重建。
     - 適合極端高併發、對延遲極度敏感且可接受短暫舊資料的場景。

### 5.3 快取雪崩（Cache Avalanche）
- **現象**：大量不同的 Key 在**同一時間點集體過期**（例如批次預熱設定了相同的 30 分鐘 TTL），或 Redis 叢集宕機，導致海量請求同時落到資料庫。
- **對策**：
  1. **隨機過期時間（TTL Jitter）**：在基礎 TTL 上加上隨機偏移量（例如 `30 分鐘 + random(0~300 秒)`），打散過期時間點。
  2. **高可用與降級**：Redis 主從 / Sentinel / Cluster 部署，搭配限流（Rate Limiting）與熔斷降級保護 DB。
  3. **多級快取**：本地快取（Caffeine）+ 分散式快取（Redis）雙層防護。

---

## 6. 一致性進階強化手段

若「先更 DB、再刪快取」發生**刪除快取失敗**（例如網路抖動導致 Redis 逾時），可依系統等級選擇補償策略：

1. **基礎級（大多數場景已足夠）**：設定合理的 **TTL 兜底**，並在刪除快取失敗時記錄 WARN / ERROR Log 與重試（Retry）。
2. **進階級（事件驅動重試）**：透過本地訊息表或 MQ（如 Redis Stream / Kafka）非同步發送「刪除快取事件」，消費端保證重試直到刪除成功。
3. **企業級（CDC / Binlog 訂閱）**：使用 Canal / Debezium 訂閱資料庫 Binlog，完全解耦業務程式碼與快取淘汰邏輯。

---

## 7. 適用與不適用場景檢查表

- **適合使用旁路緩存**：
  - 讀遠大於寫（Read / Write 比例 ≥ 10:1），如商品詳情、用戶資料、系統設定、文章內容。
  - 可接受毫秒～秒級的最終一致性。
  - 資料庫查詢成本較高（多表關聯、高併發熱點讀取）。
- **不適合單純使用旁路緩存**：
  - 高頻寫入與遞增減操作（如秒殺扣庫存、點讚計數、即時配額）→ 應改用 Redis 原子操作 + 非同步落庫。
  - 嚴格強一致性要求（如金融帳務餘額扣款）→ 應以資料庫交易為準。
