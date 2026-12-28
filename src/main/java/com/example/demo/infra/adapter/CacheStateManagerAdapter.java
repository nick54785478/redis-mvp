package com.example.demo.infra.adapter;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.redisson.api.RAtomicLong;
import org.redisson.api.RBucket;
import org.redisson.api.RList;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.CacheStateManagerPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Infrastructure Adapter] Redis 快取實作</b>
 * <p>
 * 使用 RedissonClient 作為底層驅動，實作 {@link CacheStateManagerPort}。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class CacheStateManagerAdapter implements CacheStateManagerPort {

	private final RedissonClient redissonClient;

	@Override
	public <T> void setValue(String key, T value, long ttl, TimeUnit unit) {
		RBucket<T> bucket = redissonClient.getBucket(key);

		// 擁抱 Java 8 現代化 API，將 TimeUnit 轉換為 Duration
		Duration expireDuration = Duration.ofMillis(unit.toMillis(ttl));

		// 執行寫入並設定過期時間
		bucket.set(value, expireDuration);
		log.debug("成功設置 Key-Value: [{}], TTL: {}", key, expireDuration);
	}

	@Override
	public boolean deleteKey(String key) {
		// Redisson 的 delete() 會在成功刪除時回傳 true
		boolean deleted = redissonClient.getBucket(key).delete();

		if (deleted) {
			log.debug("成功刪除資源 Key: [{}]", key);
		} else {
			log.debug("刪除略過，資源 Key 不存在: [{}]", key);
		}

		return deleted;
	}

	@Override
	public <T> void saveList(String key, Collection<T> elements, long ttl, TimeUnit unit) {
		if (elements == null || elements.isEmpty()) {
			log.warn("傳入的集合為空，略過寫入 Key: [{}]", key);
			return;
		}

		RList<T> list = redissonClient.getList(key);
		Duration expireDuration = Duration.ofMillis(unit.toMillis(ttl));

		// 實務上的防呆設計：為了確保 List 資料的一致性 (避免與舊資料混雜)，
		// 通常會在寫入前先清除既有資料，再整批 addAll
		list.delete();
		list.addAll(elements);
		list.expire(expireDuration);

		log.debug("成功設置 Key-List: [{}], 元素數量: {}, TTL: {}", key, elements.size(), expireDuration);
	}

	@Override
	public <T> T getValue(String key) {
		RBucket<T> bucket = redissonClient.getBucket(key);
		T value = bucket.get();

		if (value != null) {
			log.debug("成功讀取 Key-Value: [{}]", key);
		} else {
			log.debug("讀取略過，Key 不存在或已過期: [{}]", key);
		}

		return value;
	}

	@Override
	public <T> List<T> getList(String key) {
		RList<T> list = redissonClient.getList(key);

		// 防呆保護：如果 Key 不存在，回傳空集合，避免呼叫端發生 NPE
		if (!list.isExists()) {
			log.debug("讀取略過，Key-List 不存在或已過期: [{}]", key);
			return Collections.emptyList();
		}

		// readAll() 會將 Redis 中的 List 資料一次性拉回並轉換為 java.util.List
		List<T> result = list.readAll();
		log.debug("成功讀取 Key-List: [{}], 元素數量: {}", key, result.size());

		return result;
	}
	
	@Override
	public void initAtomicLong(String key, long value) {
	    // 透過 getAtomicLong 直接設值，這會以純數字的格式寫入 Redis
	    redissonClient.getAtomicLong(key).set(value);
	}

	@Override
	public Long getAtomicLong(String key) {
		RAtomicLong atomicLong = redissonClient.getAtomicLong(key);
		if (!atomicLong.isExists()) {
			log.debug("讀取原子長整數略過，Key 不存在: [{}]", key);
			return null;
		}
		return atomicLong.get();
	}
	
	/**
     * 執行原子遞減操作，並回傳遞減後的值 (防超賣核心)
     */
    @Override
    public Long decrement(String key) {
        // 取得 Redisson 的原子長整數操作物件
        RAtomicLong atomicLong = redissonClient.getAtomicLong(key);
        
        // 執行 decrementAndGet()，底層等同於對 Redis 發送 DECR 指令，
        // Redis 會在單線程引擎中安全的把數字減 1，並回傳減完的結果。
        return atomicLong.decrementAndGet();
    }
}