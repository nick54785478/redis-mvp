package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.demo.domain.product.aggregate.root.Product;
import com.example.demo.domain.product.aggregate.vo.ProductId;
import com.example.demo.domain.product.aggregate.vo.ProductStatus;
import com.example.demo.domain.product.event.ProductCreatedEvent;
import com.example.demo.domain.product.event.ProductStockWarmedUpEvent;
import com.example.demo.domain.product.event.ProductUpdatedEvent;

/**
 * <b>[Unit Test] Product 純 Java 領域聚合根行為與不變量測試</b>
 */
class ProductDomainTest {

	/**
	 * <p><b>Feature:</b> 商品領域聚合根建立與事件發布</p>
	 * <p><b>Scenario:</b> 建立合法商品時應初始化為 ACTIVE 並產生 ProductCreatedEvent</p>
	 * <ul>
	 *   <li><b>Given</b> 合法的商品識別碼、名稱、價格與初始庫存</li>
	 *   <li><b>When</b> 透過工廠方法 {@code Product.create} 建立商品</li>
	 *   <li><b>Then</b> 狀態應為 ACTIVE、屬性正確且發布 1 筆 {@code ProductCreatedEvent}</li>
	 * </ul>
	 */
	@Test
	void givenValidArguments_whenCreateProduct_thenActiveWithCreatedEvent() {
		// Given
		ProductId productId = ProductId.of("PROD-UNIT-001");

		// When
		Product product = Product.create(productId, "iPhone 17 Pro", "旗艦機", new BigDecimal("36900.00"), 50L);

		// Then
		assertEquals("PROD-UNIT-001", product.getProductId().getValue());
		assertEquals("iPhone 17 Pro", product.getName());
		assertEquals(ProductStatus.ACTIVE, product.getStatus());
		assertEquals(50L, product.getInitialStock());
		assertNotNull(product.getCreatedAt());

		List<Object> events = product.pullDomainEvents();
		assertEquals(1, events.size());
		assertTrue(events.get(0) instanceof ProductCreatedEvent);
		assertTrue(product.pullDomainEvents().isEmpty(), "拉取後領域事件應清空");
	}

	/**
	 * <p><b>Feature:</b> 商品靜態更新與動靜分離邊界</p>
	 * <p><b>Scenario:</b> 更新靜態詳情不應影響初始庫存，並發布 ProductUpdatedEvent</p>
	 * <ul>
	 *   <li><b>Given</b> 已建立的商品聚合根（初始庫存為 50）</li>
	 *   <li><b>When</b> 呼叫 {@code updateDetails} 修改名稱、價格與狀態</li>
	 *   <li><b>Then</b> 靜態欄位更新、初始庫存維持 50，且發布 {@code ProductUpdatedEvent}</li>
	 * </ul>
	 */
	@Test
	void givenExistingProduct_whenUpdateDetails_thenStaticFieldsUpdatedAndStockUnchanged() {
		// Given
		Product product = Product.create(ProductId.of("PROD-UNIT-002"), "舊名稱", "舊描述", new BigDecimal("1000"), 50L);
		product.pullDomainEvents();

		// When
		product.updateDetails("新名稱", "新描述", new BigDecimal("888"), ProductStatus.INACTIVE);

		// Then
		assertEquals("新名稱", product.getName());
		assertEquals("新描述", product.getDescription());
		assertEquals(new BigDecimal("888"), product.getPrice());
		assertEquals(ProductStatus.INACTIVE, product.getStatus());
		assertEquals(50L, product.getInitialStock());

		List<Object> events = product.pullDomainEvents();
		assertEquals(1, events.size());
		assertTrue(events.get(0) instanceof ProductUpdatedEvent);
	}

	/**
	 * <p><b>Feature:</b> 商品庫存預熱領域行為與不變量驗證</p>
	 * <p><b>Scenario:</b> 合法預熱更新發布 ProductStockWarmedUpEvent，非法負數應拒絕</p>
	 * <ul>
	 *   <li><b>Given</b> 已建立的商品聚合根</li>
	 *   <li><b>When</b> 更新為合法初始庫存 30，再嘗試傳入負數 -1</li>
	 *   <li><b>Then</b> 合法更新成功並發布事件；負數則拋出 {@code IllegalArgumentException}</li>
	 * </ul>
	 */
	@Test
	void givenProduct_whenUpdateInitialStock_thenValidPublishesEventAndNegativeThrows() {
		// Given
		Product product = Product.create(ProductId.of("PROD-UNIT-003"), "測試商品", "", new BigDecimal("500"), 10L);
		product.pullDomainEvents();

		// When
		product.updateInitialStock(30L);

		// Then
		assertEquals(30L, product.getInitialStock());
		List<Object> events = product.pullDomainEvents();
		assertEquals(1, events.size());
		assertTrue(events.get(0) instanceof ProductStockWarmedUpEvent);

		assertThrows(IllegalArgumentException.class, () -> product.updateInitialStock(-1L));
		assertThrows(IllegalArgumentException.class, () -> ProductId.of("   "));
		assertFalse(product.getName().isBlank());
	}
}
