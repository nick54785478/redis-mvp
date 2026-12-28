package com.example.demo.domain.product.aggregate.vo;

import java.util.Objects;

/**
 * <b>[Value Object] 商品業務識別碼</b>
 * <p>
 * 封裝商品業務鍵值的格式檢核與不可變語意，確保領域模型內部的商品識別碼永遠有效。
 * </p>
 */
public final class ProductId {

	private final String value;

	private ProductId(String value) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("商品 ID 不可為空");
		}
		String trimmed = value.trim();
		if (trimmed.length() > 64) {
			throw new IllegalArgumentException("商品 ID 長度不可超過 64 字元");
		}
		this.value = trimmed;
	}

	/**
	 * 建立商品識別碼 Value Object
	 *
	 * @param value 原始商品識別碼字串
	 * @return 有效的 {@link ProductId} 實例
	 * @throws IllegalArgumentException 當值為空或長度超過限制時拋出
	 */
	public static ProductId of(String value) {
		return new ProductId(value);
	}

	/**
	 * 取得商品識別碼原始字串值
	 *
	 * @return 去除前後空白後的商品識別碼
	 */
	public String getValue() {
		return value;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof ProductId that)) {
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
