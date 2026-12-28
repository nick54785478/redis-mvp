package com.example.demo.infra.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.demo.domain.order.aggregate.root.Order;

/**
 * <b>[Infrastructure] Spring Data JPA 訂單 Repository</b>
 */
@Repository
public interface OrderJpaRepository extends JpaRepository<Order, Long> {

	/**
	 * 透過來源事件 ID 檢查訂單是否存在 (利用 DB 索引極速查詢)
	 */
	boolean existsBySourceEventId(UUID sourceEventId);

	/**
	 * 依商品業務識別碼統計已落庫之訂單總筆數
	 *
	 * @param productId 商品業務識別碼
	 * @return 該商品之落庫訂單筆數
	 */
	long countByProductId(String productId);
}