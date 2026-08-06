package com.example.demo.infra.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.demo.application.domain.order.aggregate.Order;

/**
 * <b>[Infrastructure] Spring Data JPA 訂單 Repository</b>
 */
@Repository
public interface OrderJpaRepository extends JpaRepository<Order, Long> {

	/**
	 * 透過來源事件 ID 檢查訂單是否存在 (利用 DB 索引極速查詢)
	 */
	boolean existsBySourceEventId(UUID sourceEventId);
}