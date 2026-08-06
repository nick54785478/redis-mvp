<h1>Redis 實作 MVP 範例: Flash Sale System (秒殺搶購與高併發處理系統)</h1>

<h3> 說明 </h3>
本範例是相關 Redis 的應用，如: Lettuce、 Redisson 及 Redis Stream，僅供我自己以後要使用時可以取用相關程式碼。

有以下幾組 Ports-Adapters:

* **CacheStateManagerPort** : 定義系統所需的暫存行為，徹底隔離底層 Redis 或其他快取組件的實作細節。
* **DistributedLockerPort** : 定義業務層所需的鎖行為，用於解決分散式環境下的競態條件 (Race Condition)。
* **RateLimiterPort** : 定義業務層所需的限流行為，用於保護系統資源避免被高併發流量擊垮。採用 Token Bucket (令牌桶) 概念設計，允許一定程度的突發流量。
* **StreamEventPublisherPort** : 定義將領域事件發佈到訊息串流 (Message Stream) 的行為。

---

<h3>後端架構</h3>
此專案後端架構是基於 Clean Architecture & Hexagonal Architecture (六角型架構)

* Interface Layer (Interface Adapters, Outbound Adapters)
* Application Layer (Inbound Port, UseCase)
* Domain Layer (Entities)
* Infrastructure Layer (Frameworks & Drivers)

在此架構的優勢下，有針對各個 Port-Adapter 專寫了相關的 Integration Test (因為要介接外部依賴 Redis)，有以下幾個測試:

* CacheStateManagerTest
* TokenBucketRateLimiterTest
* DistributedLockerTest
* RedissonStreamPublisherTest
* FlashSaleConcurrencyIntegrationTest (模擬高併發情境的測試)

---

<h3>四大核心防護機制</h3>
我們透過前述的 Ports-Adapters (透過 Redis 實作) 建構了以下的防護機制:

* **宣告式 AOP 限流 (API 防護):**
  透過自定義 @FlashSaleRateLimit 註解結合 SpEL 表達式，針對每個使用者的請求進行動態限流，將過載流量於業務邏輯執行前快速攔截 (Fast Fail)，回傳 429 Too Many Requests。
* **分散式鎖防連點 (防重):**
  針對單一使用者 (userId) 加上**分散式鎖**，避免同一個人短時間內發出數十次請求導致重複購買。
* **原子遞減防超賣:**
  捨棄傳統「先讀取再寫入」的反模式，直接運用 **Redisson 的 RAtomicLong 執行原子遞減 (decrement)**，確保在萬人同時搶購時絕對不會發生超賣。
* **事件驅動非同步落庫 (削峰填谷):**
  核心搶購成功後，系統不直接寫入關聯式資料庫，而是將訂單事件推送到 Redis Stream，透過背景 Consumer Group 非同步且安全地寫入資料庫，達成系統降載與流量削峰。

---

<h3>高併發整合測試 (Integration Testing)</h3>
本專案提供強固的 Multi-threading 壓力測試（位於 FlashSaleConcurrencyIntegrationTest），利用 CountDownLatch 模擬真實世界的極端併發情境，並透過 H2 資料庫進行落庫驗證。

**1. 情境一：防連點與限流測試 (單一使用者 50 次併發)**
>   Gherkin Scenario:
>
>* Given 系統庫存充足（100 件），且該黃牛使用者的歷史購買與限流狀態已重置。
>* When 單一使用者在同一毫秒透過外掛連續發出 50 次搶購請求。
>* Then 透過 AOP 限流與分散式鎖，該使用者最終僅能成功搶購 1 次，其餘請求全數被攔截。

**2. 情境二：防超賣與非同步落庫驗證 (100 人搶 10 件庫存)**
> Gherkin Scenario:
>
>* Given 商品庫存僅剩精準 10 件，100 個不同的消費者已就緒。
>* When 100 個不同的使用者在同一瞬間按下搶購按鈕。
>* Then 系統成功防止超賣，精準只有 10 人搶購成功；且背景 Consumer 順利將事件非同步寫入資料庫，經 H2 驗證，落庫總筆數亦精準等於 10 筆。
