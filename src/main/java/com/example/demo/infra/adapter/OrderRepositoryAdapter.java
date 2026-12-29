package com.example.demo.infra.adapter;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.OrderRepositoryPort;
import com.example.demo.domain.order.aggregate.root.Order;
import com.example.demo.infra.persistence.order.entity.OrderEntity;
import com.example.demo.infra.persistence.order.repository.OrderJpaRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Infrastructure Outbound Adapter] 訂單儲存庫適配器</b>
 * <p>
 * 實作 {@link OrderRepositoryPort}，負責在純 Java 領域聚合根（{@link Order}）
 * 與 JPA 持久化實體（{@link OrderEntity}）之間進行映射，徹底隔離資料庫實作細節。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class OrderRepositoryAdapter implements OrderRepositoryPort {

	private final OrderJpaRepository jpaRepository;

	@Override
	public void save(Order order) {
		String rawOrderId = order.getOrderId().getValue();
		OrderEntity entity = jpaRepository.findByOrderId(rawOrderId)
				.map(existing -> {
					existing.setStatus(order.getStatus());
					return existing;
				})
				.orElseGet(() -> new OrderEntity(
						rawOrderId,
						order.getSourceEventId(),
						order.getUserId(),
						order.getProductId(),
						order.getStatus(),
						order.getCreatedAt()));

		jpaRepository.save(entity);
		log.debug("成功將訂單落庫，Order ID: [{}]", rawOrderId);
	}

	@Override
	public boolean existsBySourceEventId(UUID sourceEventId) {
		return jpaRepository.existsBySourceEventId(sourceEventId);
	}
}
