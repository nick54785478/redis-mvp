package com.example.demo.application.port.out;

import com.example.demo.application.contract.command.PublishOutboundEventCommand;
import com.example.demo.application.contract.event.OutboundEvent;

/**
 * <b>[Application Port] 事件串流發佈接口</b>
 * <p>
 * 定義將領域事件發佈到訊息串流 (Message Stream) 的行為， 隔離底層實作細節，方便未來抽換為 Kafka、RabbitMQ 或 Redis
 * Stream。
 * </p>
 */
public interface StreamEventPublisherPort {

	/**
     * 執行發佈事件的命令
     *
     * @param command 包含 Stream Key、符合契約的 Event 本體與可選長度限制
     * @return 基礎設施層產生的唯一訊息識別碼 (Message ID)
     */
    <T extends OutboundEvent> String publish(PublishOutboundEventCommand<T> command);
}