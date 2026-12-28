package com.example.demo.config;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.example.demo.application.contract.command.CreateProductCommand;
import com.example.demo.application.contract.command.WarmupProductStockCommand;
import com.example.demo.application.port.in.CreateProductUseCase;
import com.example.demo.application.port.in.WarmupProductStockUseCase;
import com.example.demo.domain.product.exception.ProductAlreadyExistsException;

import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Configuration] 示範測試資料初始化配置</b>
 * <p>
 * 透過 {@code app.seed.enabled=true} 啟用。應用啟動完成後，統一透過應用層 UseCase 建立示範商品至 MySQL，
 * 並同步清除殘留靜態快取與預熱 Redis 動態庫存（{@code inventory:{productId}}），確保動靜資料一致。
 * 測試環境透過 {@code app.seed.enabled=false} 關閉，避免干擾自動化整合測試。
 * </p>
 */
@Slf4j
@Configuration
@ConditionalOnProperty(prefix = "app.seed", name = "enabled", havingValue = "true")
public class DemoDataInitializer {

	/**
	 * 註冊應用啟動資料初始化執行器
	 *
	 * @param createProductUseCase      建立商品 UseCase（同步寫入 MySQL、清快取並預熱庫存）
	 * @param warmupProductStockUseCase 顯式預熱庫存 UseCase（若切換為 {@code ddl-auto=update} 時確保庫存同步）
	 * @return {@link ApplicationRunner}
	 */
	@Bean
	public ApplicationRunner seedDemoProductsRunner(
			CreateProductUseCase createProductUseCase,
			WarmupProductStockUseCase warmupProductStockUseCase) {
		return args -> {
			List<CreateProductCommand> seedProducts = List.of(
					new CreateProductCommand(
							"PROD-APPLE-WATCH",
							"Apple Watch Ultra 2",
							"鈦金屬錶殼限量秒殺款（一般搶購與旁路緩存測試）",
							new BigDecimal("27900.00"),
							100L),
					new CreateProductCommand(
							"PROD-FLASH-LIMITED",
							"RTX 5090 Founders Edition",
							"極限量 10 件高併發防超賣測試商品",
							new BigDecimal("69990.00"),
							10L),
					new CreateProductCommand(
							"PROD-SOLD-OUT",
							"AirPods Max 紀念限定版",
							"初始庫存為 0 的售完情境測試商品",
							new BigDecimal("18490.00"),
							0L));

			log.info("🌱 開始初始化示範商品資料（MySQL + Redis 庫存預熱）...");
			for (CreateProductCommand cmd : seedProducts) {
				try {
					createProductUseCase.create(cmd);
					log.info("   ✔ 已建立並預熱示範商品: [{}] {} (初始庫存: {})",
							cmd.productId(), cmd.name(), cmd.initialStock());
				} catch (ProductAlreadyExistsException ex) {
					// 若改用 ddl-auto=update，確保既存在商品的 Redis 動態庫存仍完成預熱
					warmupProductStockUseCase.warmup(new WarmupProductStockCommand(cmd.productId(), null));
					log.info("   ↻ 商品 [{}] 已存在，已重新同步 Redis 庫存預熱。", cmd.productId());
				}
			}
			log.info("🌱 示範商品資料初始化完成。");
		};
	}
}
