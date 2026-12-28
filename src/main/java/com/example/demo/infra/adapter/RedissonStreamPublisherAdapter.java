package com.example.demo.infra.adapter;

import java.util.Map;

import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.api.stream.StreamMessageId;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.StreamEventPublisherPort;
import com.example.demo.application.contract.command.PublishOutboundEventCommand;
import com.example.demo.application.contract.event.OutboundEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[Infrastructure Adapter] Redis Stream 外部事件發佈實作</b>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class RedissonStreamPublisherAdapter implements StreamEventPublisherPort {

	private final RedissonClient redissonClient;
	private final ObjectMapper objectMapper;

	@Override
	public <T extends OutboundEvent> String publish(PublishOutboundEventCommand<T> command) {
		RStream<String, Object> stream = redissonClient.getStream(command.streamKey());

		// 將 Command 內部的 OutboundEvent 轉換為 Map
		Map<String, Object> payloadMap = convertEventToMap(command.event());
		StreamMessageId messageId;

		if (command.maxLen() != null) {
			// 【終極修正點】：
			// 由於 Redisson 的 Builder 鏈在執行完 .maxLen() 後，會回傳 StreamTrimReferencesArgs，
			// 導致 Java 編譯器無法自動推斷回 StreamAddArgs。
			// 這裡直接進行強制轉型 (Cast)。因為底層的 StreamAddParams 實作了所有介面，所以這是 100% 安全的。
			@SuppressWarnings("unchecked")
			StreamAddArgs<String, Object> addArgsWithTrim = (StreamAddArgs<String, Object>) StreamAddArgs
					.entries(payloadMap).trimNonStrict().maxLen(command.maxLen());

			messageId = stream.add(addArgsWithTrim);

			log.debug("成功發佈事件 [{}] 至 Stream [{}], 限制近似長度: {}, Message ID: [{}]", command.event().eventType(),
					command.streamKey(), command.maxLen(), messageId);
		} else {
			// 無限制長度，直接建立基礎參數並寫入
			StreamAddArgs<String, Object> basicArgs = StreamAddArgs.entries(payloadMap);
			messageId = stream.add(basicArgs);

			log.debug("成功發佈事件 [{}] 至 Stream [{}], Message ID: [{}]", command.event().eventType(), command.streamKey(),
					messageId);
		}

		return messageId.toString();
	}

	private <T extends OutboundEvent> Map<String, Object> convertEventToMap(T event) {
		try {
			return objectMapper.convertValue(event, new TypeReference<Map<String, Object>>() {
			});
		} catch (IllegalArgumentException e) {
			log.error("OutboundEvent 轉換為 Map 失敗: {}", event, e);
			throw new RuntimeException("事件序列化失敗", e);
		}
	}
}