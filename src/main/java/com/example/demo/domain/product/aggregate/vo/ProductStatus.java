package com.example.demo.domain.product.aggregate.vo;

/**
 * <b>[Value Object] 商品上架狀態列舉</b>
 * <p>
 * 定義商品在業務生命週期中的販售狀態。
 * </p>
 */
public enum ProductStatus {

	/** 上架販售中 */
	ACTIVE,

	/** 已下架停售 */
	INACTIVE
}
