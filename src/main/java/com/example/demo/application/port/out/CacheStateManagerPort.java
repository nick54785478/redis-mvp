package com.example.demo.application.port.out;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * <b>[Application Port] 狀態與快取管理接口</b>
 * <p>
 * 定義系統所需的暫存行為，徹底隔離底層 Redis 或其他快取組件的實作細節。
 * </p>
 */
public interface CacheStateManagerPort {

	/**
	 * 設置單一 Key-Value，並指定過期時間
	 *
	 * @param key   唯一鍵值
	 * @param value 欲儲存的物件 (需可被序列化)
	 * @param ttl   存活時間 (Time To Live)
	 * @param unit  時間單位
	 */
	<T> void setValue(String key, T value, long ttl, TimeUnit unit);

	/**
	 * 刪除指定 Key 與其對應的值
	 *
	 * @param key 唯一鍵值
	 * @return 若刪除成功回傳 true；若 Key 不存在則回傳 false
	 */
	boolean deleteKey(String key);

	/**
	 * 設置一組 Key-Collection (以 List 為例)
	 * <p>
	 * 會將傳入的集合整批寫入底層儲存中，並設定整體的過期時間。
	 * </p>
	 *
	 * @param key      唯一鍵值
	 * @param elements 欲儲存的元素集合
	 * @param ttl      存活時間
	 * @param unit     時間單位
	 */
	<T> void saveList(String key, Collection<T> elements, long ttl, TimeUnit unit);

	/**
	 * 讀取單一 Key 對應的 Value
	 *
	 * @param key 唯一鍵值
	 * @param <T> 預期回傳的型別
	 * @return 若 Key 存在則回傳對應的物件；若不存在或已過期，則回傳 null
	 */
	<T> T getValue(String key);

	/**
	 * 讀取 Key 所對應的 List 集合
	 *
	 * @param key 唯一鍵值
	 * @param <T> 預期回傳的元素型別
	 * @return 若 Key 存在則回傳包含元素的 List；若不存在或已過期，則回傳「空集合 (Empty List)」
	 */
	<T> List<T> getList(String key);

	/**
	 * 初始化原子長整數
	 * 
	 * @param key   唯一鍵值
	 * @param value 整數值
	 */
	void initAtomicLong(String key, long value);

	/**
	 * 讀取原子長整數的當前值（動靜分離：用於查詢即時庫存）
	 *
	 * @param key 唯一鍵值
	 * @return 若 Key 存在則回傳當前數值；若 Key 不存在則回傳 null（避免與數值 0 混淆）
	 */
	Long getAtomicLong(String key);

	/**
	 * 執行原子遞減操作，並回傳遞減後的值
	 * 
	 * @param key 唯一鍵值
	 */
	Long decrement(String key);
}