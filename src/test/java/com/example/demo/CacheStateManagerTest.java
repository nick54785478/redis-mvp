package com.example.demo;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RList;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.demo.application.port.out.CacheStateManagerPort;

import static org.junit.jupiter.api.Assertions.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@SpringBootTest
class CacheStateManagerTest {

    @Autowired
    private CacheStateManagerPort cacheStateManager;

    @Autowired
    private RedissonClient redissonClient;

    private static final String TEST_KEY_VALUE = "test:cache:value:001";
    private static final String TEST_KEY_LIST = "test:cache:list:001";
    private static final String TEST_KEY_DELETE = "test:cache:delete:001";

    @BeforeEach
    void setUp() {
        // 確保測試環境的純淨：每次執行前清除相關的 Key
        redissonClient.getKeys().delete(TEST_KEY_VALUE, TEST_KEY_LIST, TEST_KEY_DELETE);
    }

    // ===================================================================================
    // setValue 測試群組
    // ===================================================================================

    /**
     * 測試設置單一 Key-Value。
     *
     * <p><b>Scenario:</b> 成功寫入資料並設定正確的存活時間
     * <ul>
     * <li><b>Given</b> 準備一組預期的字串資料與 60 秒的過期時間</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 setValue 寫入 Redis</li>
     * <li><b>Then</b> 底層 Redis 應該要存在該 Key，且 Value 與 TTL 皆符合預期</li>
     * </ul>
     */
    @Test
    void givenValidData_whenSetValue_thenStoredInRedisWithCorrectTTL() {
        // Given
        String expectedValue = "Hello, Hexagonal Architecture!";
        long ttlSeconds = 60;

        // When
        cacheStateManager.setValue(TEST_KEY_VALUE, expectedValue, ttlSeconds, TimeUnit.SECONDS);

        // Then
        RBucket<String> bucket = redissonClient.getBucket(TEST_KEY_VALUE);
        assertTrue(bucket.isExists(), "Key 應該要存在於 Redis 中");
        assertEquals(expectedValue, bucket.get(), "儲存的 Value 必須與預期相符");
        
        long remainTimeToLive = bucket.remainTimeToLive();
        assertTrue(remainTimeToLive > 0 && remainTimeToLive <= ttlSeconds * 1000,
                "TTL 應該被正確設定，目前剩餘: " + remainTimeToLive + " ms");
    }

    // ===================================================================================
    // deleteKey 測試群組
    // ===================================================================================

    /**
     * 測試刪除不存在的 Key。
     *
     * <p><b>Scenario:</b> 嘗試刪除 Redis 中沒有的資料
     * <ul>
     * <li><b>Given</b> Redis 中不存在特定的 Key</li>
     * <li><b>When</b> 透過 cacheStateManager 嘗試刪除該 Key</li>
     * <li><b>Then</b> 應該回傳 false，表示沒有發生任何刪除動作</li>
     * </ul>
     */
    @Test
    void givenKeyDoesNotExist_whenDeleteKey_thenReturnsFalse() {
        // Given
        String notExistKey = "test:cache:not_exist_key";

        // When
        boolean isDeleted = cacheStateManager.deleteKey(notExistKey);

        // Then
        assertFalse(isDeleted, "刪除不存在的 Key 應該回傳 false");
    }

    /**
     * 測試刪除存在的 Key。
     *
     * <p><b>Scenario:</b> 成功清除 Redis 中的既有資料
     * <ul>
     * <li><b>Given</b> Redis 底層已存在特定的 Key 與資料</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫刪除該 Key</li>
     * <li><b>Then</b> 應該回傳 true，且 Redis 底層的該筆資料已被徹底清除</li>
     * </ul>
     */
    @Test
    void givenKeyExists_whenDeleteKey_thenReturnsTrueAndKeyIsRemoved() {
        // Given
        redissonClient.getBucket(TEST_KEY_DELETE).set("Some Data");
        assertTrue(redissonClient.getBucket(TEST_KEY_DELETE).isExists());

        // When
        boolean isDeleted = cacheStateManager.deleteKey(TEST_KEY_DELETE);

        // Then
        assertTrue(isDeleted, "刪除存在的 Key 應該回傳 true");
        assertFalse(redissonClient.getBucket(TEST_KEY_DELETE).isExists(), "Redis 中的資料應該已被徹底清除");
    }

    // ===================================================================================
    // saveList 測試群組
    // ===================================================================================

    /**
     * 測試寫入全新的 List 集合。
     *
     * <p><b>Scenario:</b> 成功將集合寫入空的 Redis 節點中
     * <ul>
     * <li><b>Given</b> 準備一組全新的 List 集合資料</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 saveList 進行寫入</li>
     * <li><b>Then</b> 底層 Redis 應該儲存該 List，大小、內容與 TTL 皆符合預期</li>
     * </ul>
     */
    @Test
    void givenNewList_whenSaveList_thenStoredWithCorrectElementsAndTTL() {
        // Given
        List<String> mockData = Arrays.asList("A", "B", "C");

        // When
        cacheStateManager.saveList(TEST_KEY_LIST, mockData, 1, TimeUnit.HOURS);

        // Then
        RList<String> list = redissonClient.getList(TEST_KEY_LIST);
        assertEquals(3, list.size(), "List 大小應該是 3");
        assertTrue(list.containsAll(mockData), "List 應該包含所有寫入的元素");
        assertTrue(list.remainTimeToLive() > 0, "List 的 TTL 應該被設定");
    }

    /**
     * 測試覆寫已存在的 List 集合。
     *
     * <p><b>Scenario:</b> 更新快取時確保舊資料不會殘留
     * <ul>
     * <li><b>Given</b> Redis 底層已經存在舊的 List 資料，且準備了另一組全新的集合</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 saveList 寫入新集合</li>
     * <li><b>Then</b> 底層 Redis 應該只包含新集合的元素，舊資料已被徹底清除</li>
     * </ul>
     */
    @Test
    void givenExistingList_whenSaveList_thenOldDataIsCompletelyOverwritten() {
        // Given
        redissonClient.getList(TEST_KEY_LIST).addAll(Arrays.asList("A", "B", "C"));
        List<String> newData = Arrays.asList("X", "Y");

        // When
        cacheStateManager.saveList(TEST_KEY_LIST, newData, 1, TimeUnit.HOURS);

        // Then
        RList<String> updatedList = redissonClient.getList(TEST_KEY_LIST);
        assertEquals(2, updatedList.size(), "List 大小應該變成 2，證明舊資料已被清除");
        assertTrue(updatedList.containsAll(newData), "List 應該只包含新批次的元素");
        assertFalse(updatedList.contains("A"), "舊資料 A 不應該存在");
    }

    /**
     * 測試寫入 Null 集合的防呆機制。
     *
     * <p><b>Scenario:</b> 傳入 null 時應安全略過，保護既有資料
     * <ul>
     * <li><b>Given</b> Redis 中存在既有資料，且呼叫端準備傳入 null 集合</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 saveList</li>
     * <li><b>Then</b> 應該觸發略過機制，底層既有資料數量不受影響</li>
     * </ul>
     */
    @Test
    void givenNullCollection_whenSaveList_thenDoesNothingAndPreservesExistingData() {
        // Given
        redissonClient.getList(TEST_KEY_LIST).add("ExistingData");

        // When
        cacheStateManager.saveList(TEST_KEY_LIST, null, 1, TimeUnit.HOURS);

        // Then
        assertEquals(1, redissonClient.getList(TEST_KEY_LIST).size(), "傳入 Null 時，不應該影響既有資料");
    }

    /**
     * 測試寫入空集合的防呆機制。
     *
     * <p><b>Scenario:</b> 傳入空集合時應安全略過，保護既有資料
     * <ul>
     * <li><b>Given</b> Redis 中存在既有資料，且呼叫端準備傳入空集合 (Empty List)</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 saveList</li>
     * <li><b>Then</b> 應該觸發略過機制，底層既有資料數量不受影響</li>
     * </ul>
     */
    @Test
    void givenEmptyCollection_whenSaveList_thenDoesNothingAndPreservesExistingData() {
        // Given
        redissonClient.getList(TEST_KEY_LIST).add("ExistingData");

        // When
        cacheStateManager.saveList(TEST_KEY_LIST, Collections.emptyList(), 1, TimeUnit.HOURS);

        // Then
        assertEquals(1, redissonClient.getList(TEST_KEY_LIST).size(), "傳入空集合時，不應該影響既有資料");
    }

    // ===================================================================================
    // getValue 測試群組
    // ===================================================================================

    /**
     * 測試讀取不存在的單一 Key。
     *
     * <p><b>Scenario:</b> 嘗試讀取沒有快取的資料
     * <ul>
     * <li><b>Given</b> Redis 中不存在特定的 Key</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 getValue</li>
     * <li><b>Then</b> 應該安全地回傳 null</li>
     * </ul>
     */
    @Test
    void givenKeyDoesNotExist_whenGetValue_thenReturnsNull() {
        // Given
        String notExistKey = "test:cache:not_exist_read";

        // When
        String actualData = cacheStateManager.getValue(notExistKey);

        // Then
        assertNull(actualData, "讀取不存在的 Key 應該回傳 null");
    }

    /**
     * 測試讀取存在的單一 Key。
     *
     * <p><b>Scenario:</b> 成功讀取快取中的資料
     * <ul>
     * <li><b>Given</b> Redis 底層已預先寫入了特定 Key 的測試資料</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 getValue 進行讀取</li>
     * <li><b>Then</b> 回傳的內容必須與底層寫入的資料完全一致</li>
     * </ul>
     */
    @Test
    void givenKeyExists_whenGetValue_thenReturnsCorrectValue() {
        // Given
        String expectedData = "Read Test Data";
        redissonClient.getBucket(TEST_KEY_VALUE).set(expectedData);

        // When
        String actualData = cacheStateManager.getValue(TEST_KEY_VALUE);

        // Then
        assertEquals(expectedData, actualData, "透過 Adapter 讀取的資料必須與底層寫入的一致");
    }

    // ===================================================================================
    // getList 測試群組
    // ===================================================================================

    /**
     * 測試讀取不存在的 List 集合。
     *
     * <p><b>Scenario:</b> 避免讀取不存在的集合時拋出空指標例外 (NPE)
     * <ul>
     * <li><b>Given</b> Redis 中不存在特定的 List Key</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 getList</li>
     * <li><b>Then</b> 應該回傳空集合 (Empty List)，且不可回傳 null</li>
     * </ul>
     */
    @Test
    void givenKeyDoesNotExist_whenGetList_thenReturnsEmptyList() {
        // Given
        String notExistKey = "test:cache:not_exist_list";

        // When
        List<String> actualList = cacheStateManager.getList(notExistKey);

        // Then
        assertNotNull(actualList, "讀取不存在的 List 不應回傳 null");
        assertTrue(actualList.isEmpty(), "讀取不存在的 List 應該回傳空集合");
    }

    /**
     * 測試讀取存在的 List 集合。
     *
     * <p><b>Scenario:</b> 成功將底層的 Redis 集合轉換為 Java 原生 List
     * <ul>
     * <li><b>Given</b> Redis 底層已預先寫入了特定 List 的多筆測試資料</li>
     * <li><b>When</b> 透過 cacheStateManager 呼叫 getList 進行讀取</li>
     * <li><b>Then</b> 應該回傳對應的 List，大小相符且包含所有正確元素</li>
     * </ul>
     */
    @Test
    void givenKeyExists_whenGetList_thenReturnsCorrectListWithAllElements() {
        // Given
        List<String> expectedElements = Arrays.asList("Apple", "Banana", "Cherry");
        redissonClient.getList(TEST_KEY_LIST).addAll(expectedElements);

        // When
        List<String> actualList = cacheStateManager.getList(TEST_KEY_LIST);

        // Then
        assertNotNull(actualList, "讀取存在的 List 不應回傳 null");
        assertEquals(3, actualList.size(), "讀取出來的 List 大小應該為 3");
        assertTrue(actualList.containsAll(expectedElements), "讀取出來的 List 應該包含所有寫入的元素");
    }
}