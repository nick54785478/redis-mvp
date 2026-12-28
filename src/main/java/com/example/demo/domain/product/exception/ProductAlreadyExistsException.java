package com.example.demo.domain.product.exception;

/**
 * <b>[Domain Exception] 商品識別碼重複例外</b>
 * <p>
 * 當建立商品時指定的 {@code productId} 已存在於系統中時拋出。
 * </p>
 */
public class ProductAlreadyExistsException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final String productId;

	/**
	 * 建立商品已存在領域例外
	 *
	 * @param productId 重複的商品業務識別碼
	 */
	public ProductAlreadyExistsException(String productId) {
		super("商品識別碼已存在，無法重複建立: " + productId);
		this.productId = productId;
	}

	/**
	 * 取得重複的商品業務識別碼
	 *
	 * @return 商品業務識別碼
	 */
	public String getProductId() {
		return productId;
	}
}
