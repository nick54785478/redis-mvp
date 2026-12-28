package com.example.demo.domain.product.exception;

/**
 * <b>[Domain Exception] 查無商品例外</b>
 * <p>
 * 當依據商品業務識別碼查詢或操作不存在的商品時拋出。
 * </p>
 */
public class ProductNotFoundException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final String productId;

	/**
	 * 建立查無商品領域例外
	 *
	 * @param productId 查無資料的商品業務識別碼
	 */
	public ProductNotFoundException(String productId) {
		super("找不到指定的商品: " + productId);
		this.productId = productId;
	}

	/**
	 * 取得查無資料的商品業務識別碼
	 *
	 * @return 商品業務識別碼
	 */
	public String getProductId() {
		return productId;
	}
}
