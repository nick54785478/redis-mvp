package com.example.demo.infra.persistence.order.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.demo.infra.persistence.order.entity.OrderEntity;

/**
 * <b>[Infrastructure Repository] 秒殺訂單 Spring Data JPA 儲存庫</b>
 * <p>
 * 僅由基礎設施層的 {@code OrderRepositoryAdapter} 協調呼叫，不直接對應用層暴露。
 * </p>
 */
@Repository
public interface OrderJpaRepository extends JpaRepository<OrderEntity, Long> {

	/**
	 * 透過來源事件 ID 檢查訂單是否存在（利用 DB 唯一索引極速查詢）
	 *
	 * @param sourceEventId 來源事件 UUID
	 * @return 若已存在回傳 {@code true}
	 */
	boolean existsBySourceEventId(UUID sourceEventId);

	/**
	 * 依訂單業務編號查詢持久化實體
	 *
	 * @param orderId 訂單業務編號
	 * @return 對應之 {@link OrderEntity}
	 */
	Optional<OrderEntity> findByOrderId(String orderId);

	/**
	 * 依商品業務識別碼統計已落庫之訂單總筆數
	 *
	 * @param productId 商品業務識別碼
	 * @return 該商品之落庫訂單筆數
	 */
	long countByProductId(String productId);
}
