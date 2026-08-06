package com.example.demo.infra.adapter;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.example.demo.application.domain.order.aggregate.Order;
import com.example.demo.application.port.out.OrderRepositoryPort;
import com.example.demo.infra.repository.OrderJpaRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Infrastructure Adapter] 訂單儲存庫實作</b>
 * <p>
 * 實作應用層的 Port，將業務操作橋接至底層 Spring Data JPA。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class OrderRepositoryAdapter implements OrderRepositoryPort {

	private final OrderJpaRepository jpaRepository;

	@Override
	public void save(Order order) {
		// 因為 Aggregate 本身就是 JPA Entity，可以直接丟給 JpaRepository 儲存
		jpaRepository.save(order);
		log.debug("成功將訂單落庫，Order ID: [{}]", order.getOrderId());
	}

	@Override
	public boolean existsBySourceEventId(UUID sourceEventId) {
		return jpaRepository.existsBySourceEventId(sourceEventId);
	}
}