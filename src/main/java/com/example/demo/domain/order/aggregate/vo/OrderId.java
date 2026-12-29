package com.example.demo.domain.order.aggregate.vo;

import java.util.Objects;
import java.util.UUID;

/**
 * <b>[Value Object] 訂單業務識別碼</b>
 * <p>
 * 封裝訂單業務主鍵（Business Key，例如 {@code ORD-A1B2C3D4}）之產生與不變量檢核，
 * 保證領域層內部的訂單編號永遠合法且不可變。
 * </p>
 */
public final class OrderId {

	private static final String PREFIX = "ORD-";
	private static final int MAX_LENGTH = 32;

	private final String value;

	private OrderId(String value) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("訂單編號不可為空");
		}
		String trimmed = value.trim();
		if (trimmed.length() > MAX_LENGTH) {
			throw new IllegalArgumentException("訂單編號長度不可超過 " + MAX_LENGTH + " 字元");
		}
		this.value = trimmed;
	}

	/**
	 * 產生一組新的訂單業務編號
	 * <p>
	 * 實務上可替換為 Snowflake 等分散式時間有序序號演算法。
	 * </p>
	 *
	 * @return 新產生的 {@link OrderId}
	 */
	public static OrderId generate() {
		return new OrderId(PREFIX + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
	}

	/**
	 * 由既有字串還原訂單業務編號 Value Object
	 *
	 * @param value 既有訂單編號字串
	 * @return 有效的 {@link OrderId}
	 * @throws IllegalArgumentException 當編號為空白或超過長度上限時拋出
	 */
	public static OrderId of(String value) {
		return new OrderId(value);
	}

	/**
	 * 取得訂單編號原始字串值
	 *
	 * @return 訂單編號字串
	 */
	public String getValue() {
		return value;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof OrderId that)) {
			return false;
		}
		return Objects.equals(value, that.value);
	}

	@Override
	public int hashCode() {
		return Objects.hash(value);
	}

	@Override
	public String toString() {
		return value;
	}
}
