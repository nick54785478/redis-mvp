# 擴充設計文件：Product 動靜分離與旁路緩存（Cache-Aside）防護架構

## 1. 背景與設計目標

本專案目前已實作「秒殺寫入側（Write-Behind）」的四大核心防護（AOP 限流、分散式鎖防連點、原子扣減防超賣、Redis Stream 非同步落庫）。為了讓本 Redis 模組涵蓋完整的**高併發讀寫雙側模式**，本次新增 **商品領域（`Product`）**，採用高併發電商核心原則——**動靜分離（Static vs Dynamic Data Separation）**，將「商品靜態詳情」與「秒殺即時庫存」解耦設計：

1. **動靜分離（核心原則）**：
   - **靜態商品詳情（讀多寫少）**：`name`、`description`、`price`、`status`、`initialStock` → 獨立存放於 `cache:product:detail:{productId}`，採用 **旁路緩存（Cache-Aside）**。
   - **動態即時庫存（高頻寫入）**：剩餘可搶購數量 → 獨立存放於既有 `inventory:{productId}`（`RAtomicLong`），**絕不混入靜態詳情快取**，避免每次秒殺扣庫存都觸發詳情快取失效風暴（Cache Thrashing）。
2. **防快取擊穿（Mutex 雙重檢查鎖, DCL）**：複用現有 `DistributedLockerPort`，熱點商品靜態快取過期瞬間，高併發查詢僅放行 1 個執行緒回源查 DB。
3. **防快取穿透（空值哨兵快取, Null Sentinel）**：查無商品時於 Redis 寫入短 TTL 的空值標記，阻擋惡意重複查詢打穿 DB；建立該商品時主動清除空值標記。
4. **防快取雪崩（TTL Jitter）**：寫入正常商品靜態快取時於基礎 TTL 疊加隨機偏移時間，避免大量 Key 同時失效。
5. **查詢端動靜組裝 + 獨立庫存端點**：支援 `GET /api/v1/products/{productId}` 後端組裝回傳「靜態詳情 + 即時剩餘庫存」，同時提供 `GET /api/v1/products/{productId}/stock` 讓前端可完全分離輪詢動態庫存。

---

## 2. 架構規範對齊（DDD & Hexagonal Architecture）

本設計嚴格遵循工作區 `.agnents/AGENTS.md` 規範：

- **Domain Layer 純粹性（Pure Java）**：`Product` Aggregate 內**嚴禁**使用 Spring、JPA、Lombok、Jackson 註解；所有欄位封裝，狀態異動皆透過具備業務語意的行為方法進行。
- **CQRS 分離**：區分 `ProductCommandService`（建立／更新商品、預熱庫存與快取淘汰）與 `ProductQueryService`（動靜分離查詢與快取防護）。
- **Pure Data Carrier + Assembler**：
  - Application 層的 `*Result` 與 Presentation 層的 `*Resource` 皆為純資料載體，不包含任何轉換方法。
  - 轉換職責獨立由 `ProductDtoAssembler` 與 `ProductResourceAssembler` 承擔。
- **與現有專案目錄銜接說明**：
  - 延續現有專案頂層套件 `iface`（表現層）與 `infra`（基礎設施層），內部嚴格依循 `AGENTS.md` 的垂直切片與 10 大命名規範（如 `persistence/product/entity/ProductEntity`、`resource/in`、`resource/out`、`assembler/`）。

---

## 3. 動靜分離總覽

```mermaid
flowchart LR
    Client["前端 / 壓測客戶端"]

    subgraph ReadPath["讀取路徑 (ProductQueryService)"]
        GetDetail["GET /api/v1/products/{id}"]
        GetStock["GET /api/v1/products/{id}/stock"]
    end

    subgraph WritePath["寫入路徑 (Command / FlashSale)"]
        CmdProduct["ProductCommandService - Create / Update / Warmup"]
        FlashSale["FlashSaleApplicationService - 秒殺搶購 (既有)"]
    end

    subgraph RedisLayer["Redis 動靜分離儲存"]
        StaticCache["靜態詳情快取 cache:product:detail:{id} (Cache-Aside + DCL + Null + Jitter)"]
        DynamicStock["即時動態庫存 inventory:{id} (RAtomicLong 原子計數)"]
    end

    subgraph DBLayer["MySQL 資料庫 (redis_flash_sale)"]
        ProductTable["products 表 (靜態資訊 + initial_stock)"]
    end

    Client --> GetDetail
    Client --> GetStock
    GetDetail -->|1. Cache-Aside 讀靜態| StaticCache
    StaticCache -.->|Miss 時加鎖回源| ProductTable
    GetDetail -->|2. 純記憶體讀即時庫存| DynamicStock
    GetStock -->|僅讀即時庫存| DynamicStock

    CmdProduct -->|先更 DB, Commit 後刪靜態快取| ProductTable
    CmdProduct -.->|afterCommit DEL| StaticCache
    CmdProduct -.->|Create / Warmup 初始化| DynamicStock
    FlashSale -->|DECR 原子扣減, 不碰靜態快取| DynamicStock
```

### 動靜邊界鐵律
1. **秒殺扣減絕不淘汰靜態快取**：`FlashSaleApplicationService` 僅操作 `inventory:{productId}`，不碰 `cache:product:detail:{productId}`。
2. **更新靜態資訊絕不覆寫即時庫存**：`UpdateProductUseCase` 僅更新商品名稱、描述、價格、狀態，Commit 後僅刪除 `cache:product:detail:{productId}`，絕不異動 `inventory:{productId}`。
3. **讀路徑絕不自動把 `initialStock` 補寫回 `inventory:{productId}`**：若 Redis 庫存鍵尚未預熱或已清除，查詢僅安全回傳 `availableStock = 0` 並記錄 `WARN`，必須由建立商品或顯式預熱 API（`WarmupProductStockUseCase`）初始化，防止已售完商品在快取遺失後意外滿血復活造成超賣。
4. **負數庫存顯示正規化**：既有秒殺 `decrement` 在賣完後可能將 `inventory:{productId}` 扣成負值（例如 `-1`、`-90`），查詢組裝回傳時統一以 `Math.max(0L, rawStock)` 正規化為 `0`，同時附帶 `soldOut = (availableStock <= 0)`。

---

## 4. 套件結構與物件命名規劃

```text
com.example.demo
├── domain
│   └── product                                      # [垂直切片] Product Aggregate 邊界 (Pure Java)
│       ├── aggregate
│       │   ├── root
│       │   │   └── Product.java                     # Aggregate Root (無 Lombok / 無 JPA)
│       │   └── vo
│       │       ├── ProductId.java                   # Value Object (防空值與格式檢核)
│       │       └── ProductStatus.java               # Enum: ACTIVE, INACTIVE
│       ├── event
│       │   ├── ProductCreatedEvent.java             # Domain Event (N + Ved + Event)
│       │   ├── ProductUpdatedEvent.java             # Domain Event (N + Ved + Event)
│       │   └── ProductStockWarmedUpEvent.java       # Domain Event (N + Ved + Event)
│       └── exception
│           ├── ProductNotFoundException.java        # 領域例外 -> HTTP 404
│           └── ProductAlreadyExistsException.java   # 領域例外 -> HTTP 409
│
├── application
│   ├── port
│   │   ├── in
│   │   │   ├── CreateProductUseCase.java            # 建立商品 + 自動預熱初始庫存
│   │   │   ├── UpdateProductUseCase.java            # 更新靜態商品資訊 + Commit 後刪靜態快取
│   │   │   ├── WarmupProductStockUseCase.java       # 顯式預熱／重置 Redis 即時庫存
│   │   │   ├── GetProductUseCase.java               # 動靜組裝查詢 (靜態 Cache-Aside + 即時庫存)
│   │   │   └── GetProductStockUseCase.java          # 純動態即時庫存查詢
│   │   └── out
│   │       ├── ProductRepositoryPort.java           # 商品持久化 Port
│   │       ├── CacheStateManagerPort.java           # [既有擴充] 新增 getAtomicLong(String key)
│   │       └── DistributedLockerPort.java           # [既有] Redis 分散式鎖 Port
│   ├── contract
│   │   ├── command
│   │   │   ├── CreateProductCommand.java            # V + N + Command
│   │   │   ├── UpdateProductCommand.java            # V + N + Command
│   │   │   ├── WarmupProductStockCommand.java       # V + N + Command
│   │   │   └── PublishOutboundEventCommand.java     # [既有整併]
│   │   ├── query
│   │   │   ├── GetProductQuery.java                 # V + N + Query
│   │   │   └── GetProductStockQuery.java            # V + N + Query
│   │   ├── dto
│   │   │   ├── ProductGottenResult.java             # N + Gotten + Result (靜態欄位 + availableStock + soldOut)
│   │   │   ├── ProductStockGottenResult.java        # N + Gotten + Result (productId + availableStock + soldOut)
│   │   │   └── ProductCacheSnapshot.java            # 靜態快取快照 + 空值哨兵 (不含即時庫存)
│   │   └── event
│   │       ├── OutboundEvent.java                   # [既有整併]
│   │       └── OrderCreatedOutboundEvent.java       # [既有整併]
│   ├── exception
│   │   └── RateLimitExceededException.java          # [既有獨立] 應用層例外
│   ├── assembler
│   │   └── ProductDtoAssembler.java                 # Domain / Snapshot <-> Result 轉換
│   └── service
│       ├── ProductCommandService.java               # 實作 Create / Update / Warmup UseCase
│       └── ProductQueryService.java                 # 實作 GetProduct / GetProductStock UseCase
│
├── infra
│   ├── persistence
│   │   └── product
│   │       ├── entity
│   │       │   └── ProductEntity.java               # JPA Entity (嚴格以 Entity 結尾)
│   │       └── repository
│   │           └── ProductJpaRepository.java        # Spring Data JPA Repository
│   └── adapter
│       ├── ProductRepositoryAdapter.java            # 實作 ProductRepositoryPort (Entity <-> Domain)
│       └── CacheStateManagerAdapter.java            # [既有擴充] 實作 getAtomicLong (RAtomicLong.isExists + get)
│
└── iface
    ├── rest
    │   └── ProductController.java                   # REST API (POST / GET / PUT / Stock)
    ├── resource
    │   ├── in
    │   │   ├── CreateProductResource.java           # V + N + Resource
    │   │   ├── UpdateProductResource.java           # V + N + Resource
    │   │   └── WarmupProductStockResource.java      # V + N + Resource
    │   └── out
    │       ├── ProductCreatedResource.java          # N + Ved + Resource
    │       ├── ProductUpdatedResource.java          # N + Ved + Resource
    │       ├── ProductRetrievedResource.java        # N + Ved + Resource
    │       └── ProductStockRetrievedResource.java   # N + Ved + Resource
    ├── assembler
    │   └── ProductResourceAssembler.java            # Resource <-> Command/Query/Result 轉換
    └── exception                                    # 既有 GlobalExceptionHandler 補上 404 / 409 處理
```

---

## 5. 領域模型、Port 擴充與資料表設計

### 5.1 `Product` Aggregate Root（Pure Java）

| 屬性 | 型別 | 分類 | 說明 |
| :--- | :--- | :---: | :--- |
| `productId` | `ProductId` | 靜態 | 商品業務識別碼（如 `PROD-APPLE-WATCH`），不可為空 |
| `name` | `String` | 靜態 | 商品名稱，不可為空 |
| `description` | `String` | 靜態 | 商品詳細說明 |
| `price` | `BigDecimal` | 靜態 | 單價，必須 `>= 0` |
| `status` | `ProductStatus` | 靜態 | 商品狀態（`ACTIVE` / `INACTIVE`） |
| `initialStock` | `long` | 設定值 | 活動初始配置庫存（必須 `>= 0`），用於預熱 `inventory:{id}`，**非即時剩餘庫存** |
| `createdAt` | `Instant` | 靜態 | 建立時間 |
| `updatedAt` | `Instant` | 靜態 | 最後更新時間 |

核心業務方法：
- `Product.create(ProductId productId, String name, String description, BigDecimal price, long initialStock)`：驗證所有不變量，預設狀態為 `ACTIVE`，註冊 `ProductCreatedEvent`。
- `Product.reconstitute(...)`：供 `ProductRepositoryAdapter` 從 `ProductEntity` 還原領域物件。
- `updateDetails(String name, String description, BigDecimal price, ProductStatus status)`：僅更新靜態欄位並註冊 `ProductUpdatedEvent`（**不異動庫存**）。
- `updateInitialStock(long newInitialStock)`：驗證 `>= 0`，更新活動初始庫存設定並註冊 `ProductStockWarmedUpEvent`。

### 5.2 既有 `CacheStateManagerPort` 最小擴充

由於 Redisson 的 `RAtomicLong` 以純整數字串格式儲存於 Redis，無法透過 `RBucket`（`getValue`）直接反序列化讀取，因此在 `CacheStateManagerPort` 補充一個純型別方法：

```java
/**
 * 讀取原子長整數的當前值（動靜分離：用於查詢即時庫存）
 *
 * @param key 唯一鍵值
 * @return 若 Key 存在回傳當前數值；若 Key 不存在回傳 null（避免與庫存為 0 混淆）
 */
Long getAtomicLong(String key);
```

對應 `CacheStateManagerAdapter` 實作：
```java
@Override
public Long getAtomicLong(String key) {
    RAtomicLong atomicLong = redissonClient.getAtomicLong(key);
    if (!atomicLong.isExists()) {
        return null;
    }
    return atomicLong.get();
}
```

### 5.3 資料庫 Schema（`products` 表，對應 `ProductEntity`）

```sql
CREATE TABLE products (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    product_id    VARCHAR(64)    NOT NULL UNIQUE,
    name          VARCHAR(128)   NOT NULL,
    description   VARCHAR(1024),
    price         DECIMAL(12, 2) NOT NULL,
    status        VARCHAR(32)    NOT NULL,
    initial_stock BIGINT         NOT NULL,
    created_at    TIMESTAMP      NOT NULL,
    updated_at    TIMESTAMP      NOT NULL
);
```

---

## 6. 快取 Key 規範、空值哨兵與 TTL 策略

### 6.1 Redis Key 與 TTL 規劃

| Key 格式 | 動／靜分類 | 用途 | TTL 策略 |
| :--- | :---: | :--- | :--- |
| `cache:product:detail:{productId}` | 靜態 | 商品靜態詳情快取（或空值哨兵） | **正常商品**：基礎 `600 秒` + 隨機 Jitter `0 ~ 180 秒`（防雪崩）<br>**空值哨兵**：短 TTL `60 秒`（防穿透） |
| `lock:cache:product:detail:{productId}` | 防護鎖 | 防快取擊穿互斥鎖 | `waitTime = 3 秒`、`leaseTime = 5 秒`（`DistributedLockerPort.executeWithLock`） |
| `inventory:{productId}` | 動態 | 秒殺即時庫存（與既有 `FlashSaleApplicationService` 共用） | 由建立／預熱顯式設定，無自動過期（避免活動中庫存憑空消失） |

### 6.2 靜態快取快照與空值哨兵（`ProductCacheSnapshot`）

為區分「**Cache Miss（Redis 無此 Key）**」與「**防穿透空值命中（DB 確定查無此商品）**」，且確保不把即時庫存塞進靜態快取，設計不可變且可序列化的快照載體：

```java
public record ProductCacheSnapshot(
    boolean missing,          // true = 防穿透空值哨兵；false = 有效靜態商品
    String productId,
    String name,
    String description,
    BigDecimal price,
    String status,
    long initialStock,
    Instant createdAt,
    Instant updatedAt
) implements Serializable {
    public static ProductCacheSnapshot notFound(String productId) {
        return new ProductCacheSnapshot(true, productId, null, null, null, null, 0L, null, null);
    }
}
```

- `getValue(cacheKey) == null` → **Cache Miss**，進入 DCL 加鎖回源。
- `snapshot != null && snapshot.missing()` → **命中防穿透空值快取**，直接拋出 `ProductNotFoundException`（404）。
- `snapshot != null && !snapshot.missing()` → **命中靜態快取**，接著讀取動態庫存組裝回傳。

---

## 7. 核心執行時序流程

### 7.1 動靜組裝查詢流程（`ProductQueryService.getProduct`）

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant QuerySvc as ProductQueryService
    participant Redis as CacheStateManagerPort
    participant Lock as DistributedLockerPort
    participant DB as ProductRepositoryPort

    Client->>QuerySvc: getProduct(GetProductQuery)
    QuerySvc->>Redis: 1. getValue("cache:product:detail:{id}")

    alt 命中空值哨兵 (missing == true)
        Redis-->>QuerySvc: ProductCacheSnapshot(missing=true)
        QuerySvc-->>Client: throw ProductNotFoundException (404)
    else Cache Miss (回傳 null)
        QuerySvc->>Lock: 2. executeWithLock("lock:cache:product:detail:{id}", 3s, 5s)
        Note over QuerySvc,Redis: 取得鎖後執行第二次檢查 (Double-Check)
        QuerySvc->>Redis: 3. getValue("cache:product:detail:{id}")
        alt 二次檢查仍為 Miss
            QuerySvc->>DB: 4. findByProductId(id)
            alt DB 有資料
                DB-->>QuerySvc: Optional.of(Product)
                QuerySvc->>Redis: 5a. setValue(key, snapshot, 600 + jitter(0..180) s)
            else DB 查無資料
                DB-->>QuerySvc: Optional.empty()
                QuerySvc->>Redis: 5b. setValue(key, snapshot(missing=true), 60s)
                QuerySvc-->>Client: throw ProductNotFoundException (404)
            end
        end
        Lock-->>QuerySvc: 釋放鎖
    end

    Note over QuerySvc,Redis: 已取得有效靜態快照，接著獨立讀取動態即時庫存
    QuerySvc->>Redis: 6. getAtomicLong("inventory:{id}")
    Redis-->>QuerySvc: rawStock (若為 null 或 < 0 皆正規化為 0)
    QuerySvc-->>Client: ProductGottenResult (靜態詳情 + availableStock + soldOut)
```

### 7.2 建立與更新流程（`ProductCommandService`）

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant CmdSvc as ProductCommandService
    participant DB as ProductRepositoryPort
    participant TxSync as TransactionSynchronization
    participant Redis as CacheStateManagerPort

    rect rgb(235, 248, 255)
        Note over Client,Redis: 建立商品 (CreateProductUseCase)
        Client->>CmdSvc: createProduct(CreateProductCommand)
        CmdSvc->>DB: 1. 檢核 productId 不重複並寫入 Product
        CmdSvc->>TxSync: 2. 註冊 afterCommit
        DB-->>CmdSvc: COMMIT
        TxSync->>Redis: 3. deleteKey("cache:product:detail:{id}") (清除可能殘留的空值哨兵)
        TxSync->>Redis: 4. initAtomicLong("inventory:{id}", initialStock) (自動預熱庫存)
    end

    rect rgb(245, 245, 245)
        Note over Client,Redis: 更新靜態商品 (UpdateProductUseCase)
        Client->>CmdSvc: updateProduct(UpdateProductCommand)
        CmdSvc->>DB: 1. 讀取並更新靜態欄位 (不動庫存)
        CmdSvc->>TxSync: 2. 註冊 afterCommit
        DB-->>CmdSvc: COMMIT
        TxSync->>Redis: 3. deleteKey("cache:product:detail:{id}") (僅刪靜態快取)
    end
```

### 7.3 顯式預熱／重置庫存流程（`WarmupProductStockUseCase`）
1. 驗證商品存在於 DB；若請求帶入新的 `stock` 數值，透過 `product.updateInitialStock(stock)` 更新 DB 並儲存；若未帶入（`null`），則以 DB 既有的 `product.getInitialStock()` 作為預熱值。
2. 於 `afterCommit` 執行：
   - `cacheStateManager.initAtomicLong("inventory:" + productId, targetStock)`
   - 若 `initialStock` 有變更，一併 `deleteKey("cache:product:detail:" + productId)`。

---

## 8. REST API 契約設計（`ProductController`）

Base Path：`/api/v1/products`

| Method | Path | UseCase | Request Resource | Response Resource | 狀態碼 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/products` | `CreateProductUseCase` | `CreateProductResource` | `ProductCreatedResource` | `201 Created` / `400` / `409` |
| `GET` | `/api/v1/products/{productId}` | `GetProductUseCase` | Path Variable | `ProductRetrievedResource` | `200 OK` / `404 Not Found` |
| `PUT` | `/api/v1/products/{productId}` | `UpdateProductUseCase` | `UpdateProductResource` | `ProductUpdatedResource` | `200 OK` / `400` / `404` |
| `GET` | `/api/v1/products/{productId}/stock` | `GetProductStockUseCase` | Path Variable | `ProductStockRetrievedResource` | `200 OK` / `404 Not Found` |
| `POST` | `/api/v1/products/{productId}/stock/warmup` | `WarmupProductStockUseCase` | `WarmupProductStockResource` | `ProductStockRetrievedResource` | `200 OK` / `400` / `404` |

### Response 範例（`GET /api/v1/products/PROD-APPLE-WATCH`）
```json
{
  "productId": "PROD-APPLE-WATCH",
  "name": "Apple Watch Ultra 2",
  "description": "限量秒殺鈦金屬錶殼版本",
  "price": 27900.00,
  "status": "ACTIVE",
  "initialStock": 100,
  "availableStock": 97,
  "soldOut": false,
  "createdAt": "2026-12-28T15:50:00Z",
  "updatedAt": "2026-12-28T15:50:00Z"
}
```

### 例外對應（擴充 `GlobalExceptionHandler`）
- `ProductNotFoundException` → `HTTP 404 Not Found`（`error: "Not Found"`）
- `ProductAlreadyExistsException` → `HTTP 409 Conflict`（`error: "Conflict"`）

---

## 9. 測試與驗證計畫（BDD / Gherkin）

實作完成後，撰寫 `ProductCacheAsideIntegrationTest`，搭配 `@MockitoSpyBean` 監控 `ProductRepositoryPort`（或 `ProductJpaRepository`）實際回源次數，驗證以下 7 組核心情境：

1. **Scenario 1：首次查詢回源與二次查詢快取命中（Cache-Aside 基本流程）**
   - **Given** MySQL 已存在商品 `PROD-001`（已預熱庫存 50），且靜態快取為空
   - **When** 連續查詢 `PROD-001` 兩次
   - **Then** 兩次皆回傳正確商品與 `availableStock = 50`，但 DB 查詢方法**僅被呼叫 1 次**，且靜態快取 TTL 落在 `600s ~ 780s` 區間內。

2. **Scenario 2：防快取穿透（空值哨兵快取）**
   - **Given** DB 與 Redis 皆不存在 `PROD-NOT-EXIST`
   - **When** 連續查詢 `PROD-NOT-EXIST` 5 次
   - **Then** 5 次皆拋出 `ProductNotFoundException`（API 回傳 404），但 DB 查詢方法**僅被呼叫 1 次**，且 Redis 存有 `missing = true` 空值哨兵（TTL ≤ 60 秒）。

3. **Scenario 3：空值快取於建立商品後自動失效並預熱庫存**
   - **Given** 查詢不存在的 `PROD-NEW-01` 已於 Redis 寫入空值哨兵
   - **When** 呼叫 `CreateProductUseCase` 建立 `PROD-NEW-01`（`initialStock = 20`），接著立即查詢
   - **Then** 空值哨兵已被清除、Redis `inventory:PROD-NEW-01 = 20`，查詢立即回傳正確商品與 `availableStock = 20`。

4. **Scenario 4：防快取擊穿（50 併發請求 + 雙重檢查鎖）**
   - **Given** 熱門商品 `PROD-HOT-01` 存在於 MySQL，但靜態快取剛好過期（被刪除）
   - **When** 使用 `CountDownLatch` 模擬 50 個執行緒在同一毫秒同時查詢 `PROD-HOT-01`
   - **Then** 50 個請求皆成功回傳正確商品，且底層 DB 查詢方法**精準僅被呼叫 1 次**（其餘 49 個執行緒透過 DCL 直接命中重建後的靜態快取）。

5. **Scenario 5：更新商品靜態資訊觸發快取淘汰（且不影響即時庫存）**
   - **Given** `PROD-001` 原價 `1000` 已快取於 Redis，且透過秒殺已消耗 3 件庫存（`inventory:PROD-001 = 7`）
   - **When** 呼叫 `UpdateProductUseCase` 將價格改為 `899`
   - **Then** 舊靜態快取被刪除，下次查詢回源拿到新價格 `899`，且**即時庫存仍精準維持 `7`**。

6. **Scenario 6：動靜分離驗證（秒殺高頻扣庫存不觸發靜態快取失效，負數庫存安全顯示為 0）**
   - **Given** `PROD-FLASH-01`（`initialStock = 3`）已建立並載入靜態快取
   - **When** 5 位使用者執行秒殺搶購（3 位成功、2 位售完，Redis `inventory:PROD-FLASH-01` 被扣為負數），接著查詢 `GET /api/v1/products/PROD-FLASH-01`
   - **Then** 查詢結果為 `availableStock = 0`、`soldOut = true`，且**全程未觸發額外 DB 回源查詢**（靜態快取命中率 100%）。

7. **Scenario 7：顯式預熱／重置庫存 API 驗證**
   - **Given** `PROD-FLASH-01` 已售完（`availableStock = 0`）
   - **When** 呼叫 `WarmupProductStockUseCase` 補貨重置為 `30`
   - **Then** `GET /api/v1/products/PROD-FLASH-01/stock` 立即回傳 `availableStock = 30`、`soldOut = false`。

---

## 10. 實作階段檢核表

- [x] 擴充 `CacheStateManagerPort` 與 `CacheStateManagerAdapter`，新增 `getAtomicLong(String key)`
- [x] 建立 `domain/product`（`Product`、`ProductId`、`ProductStatus`、Domain Events、領域例外 — 純 Java）
- [x] 建立 `application` 層 UseCase、Command、Query、Result、`ProductCacheSnapshot`、`ProductDtoAssembler`
- [x] 實作 `ProductQueryService`（動靜組裝 + Cache-Aside + DCL + 空值哨兵 + TTL Jitter + 負數庫存正規化）
- [x] 實作 `ProductCommandService`（`afterCommit` 刪快取 + 自動預熱庫存 + 顯式預熱 API）
- [x] 建立 `infra/persistence/product`（`ProductEntity`、`ProductJpaRepository`）與 `ProductRepositoryAdapter`
- [x] 建立 `iface` 層 `ProductController`、`Resource`、`ProductResourceAssembler` 並於 `GlobalExceptionHandler` 補上 404 / 409 處理
- [x] 撰寫並執行 `ProductDomainTest` 與 `ProductCacheAsideIntegrationTest`（全部通過）
