package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamMessageId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.demo.application.port.out.StreamEventPublisherPort;
import com.example.demo.application.contract.command.PublishOutboundEventCommand;
import com.example.demo.application.contract.event.OutboundEvent;
import static org.junit.jupiter.api.Assertions.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@SpringBootTest
class RedissonStreamPublisherTest {

	@Autowired
	private StreamEventPublisherPort streamPublisher;

	@Autowired
	private RedissonClient redissonClient;

	private static final String TEST_STREAM_KEY = "test:stream:outbound:events";

	@BeforeEach
	void setUp() {
		// 確保每次測試前，Redis 中的 Stream 是乾淨的
		redissonClient.getKeys().delete(TEST_STREAM_KEY);
	}

	// ===================================================================================
	// 1. 測試專用 Mock Event (實作 OutboundEvent 契約)
	// ===================================================================================

	/**
	 * 用於測試的具體事件類別，嚴格實作 OutboundEvent 契約。 透過 Java Record 自動產生與介面對應的 getter 方法。
	 */
	public record DocumentUploadedOutboundEvent(UUID eventId, String eventType, String tenantId, Instant occurredAt,
			// 以下為特有業務欄位
			String documentId, String uploaderId) implements OutboundEvent {
	}

	// ===================================================================================
	// 2. 測試案例
	// ===================================================================================

	/**
	 * 測試發佈無長度限制的外部整合事件。
	 *
	 * <p>
	 * <b>Scenario:</b> 確保實作了外部契約的事件能被正確轉換並寫入 Redis Stream
	 * <ul>
	 * <li><b>Given</b> 實例化 DocumentUploadedOutboundEvent，並透過原生建構子包裝進 Command
	 * (maxLen 帶 null)</li>
	 * <li><b>When</b> 透過 streamPublisher 執行 publish 命令</li>
	 * <li><b>Then</b> 應該產生有效的 Message ID，且底層資料包含契約定義的欄位 (如 tenantId, eventId)</li>
	 * </ul>
	 */
	@Test
    void givenOutboundEventCommand_whenPublish_thenContractFieldsAreSerialized() {
        // Given
        DocumentUploadedOutboundEvent event = new DocumentUploadedOutboundEvent(
                UUID.randomUUID(),
                "TenantDocumentUploaded",
                "TENANT-TPE-001",
                Instant.now(),
                "DOC-1024",
                "USER-5566"
        );

        PublishOutboundEventCommand<DocumentUploadedOutboundEvent> command =
                new PublishOutboundEventCommand<>(TEST_STREAM_KEY, event, null);

        // When
        String messageId = streamPublisher.publish(command);

        // Then
        assertNotNull(messageId, "發佈成功應回傳 Message ID");

        RStream<String, Object> stream = redissonClient.getStream(TEST_STREAM_KEY);
        
        // 【修正點 1】：使用 isExists() 與 size() 判斷狀態
        assertTrue(stream.isExists(), "Stream 應該要被建立並存在");
        assertEquals(1, stream.size(), "Stream 中應有 1 筆資料");

        // 【修正點 2】：完整傳入 count, startId, endId 參數
        // MIN 代表從頭開始，MAX 代表到最新的一筆，1 代表只取 1 筆
        Map<StreamMessageId, Map<String, Object>> messages = 
                stream.range(1, StreamMessageId.MIN, StreamMessageId.MAX);
        
        Map<String, Object> retrievedMap = messages.values().iterator().next();

        // 驗證契約的共用元數據 (Metadata)
        assertEquals("TenantDocumentUploaded", retrievedMap.get("eventType"), "事件類型應相符");
        assertEquals("TENANT-TPE-001", retrievedMap.get("tenantId"), "租戶 ID 應相符");
        assertEquals(event.eventId().toString(), retrievedMap.get("eventId"), "事件 ID 應相符");

        // 驗證業務資料
        assertEquals("DOC-1024", retrievedMap.get("documentId"), "業務欄位 documentId 應相符");
    }

	/**
	 * 測試發佈帶有最大長度限制 (MAXLEN ~) 的外部整合事件。
	 *
	 * <p>
	 * <b>Scenario:</b> 確保加入 maxLen 參數後，寫入操作不會拋出轉型或編譯異常
	 * <ul>
	 * <li><b>Given</b> 實例化 DocumentUploadedOutboundEvent，並透過原生建構子設定 maxLen 限制</li>
	 * <li><b>When</b> 透過 streamPublisher 執行 publish 命令</li>
	 * <li><b>Then</b> 應該成功寫入不報錯，並產生有效的 Message ID</li>
	 * </ul>
	 */
	@Test
    void givenCommandWithMaxLen_whenPublish_thenExecutesWithoutErrors() {
        // Given
        DocumentUploadedOutboundEvent event = new DocumentUploadedOutboundEvent(
                UUID.randomUUID(),
                "TenantDocumentUploaded",
                "TENANT-TPE-002",
                Instant.now(),
                "DOC-9999",
                "USER-7788"
        );

        PublishOutboundEventCommand<DocumentUploadedOutboundEvent> command =
                new PublishOutboundEventCommand<>(TEST_STREAM_KEY, event, 1000);

        // When
        String messageId = streamPublisher.publish(command);

        // Then
        assertNotNull(messageId, "發佈成功應回傳 Message ID");

        RStream<String, Object> stream = redissonClient.getStream(TEST_STREAM_KEY);
        
        // 【修正點 1】：使用 isExists() 確保寫入成功
        assertTrue(stream.isExists(), "Stream 應該要被建立並存在");
        assertTrue(stream.size() > 0, "Stream 內應該要有資料");
        
        // 【修正點 2】：完整傳入 count, startId, endId 參數
        Map<StreamMessageId, Map<String, Object>> messages = 
                stream.range(1, StreamMessageId.MIN, StreamMessageId.MAX);
        Map<String, Object> retrievedMap = messages.values().iterator().next();
        
        assertEquals("TENANT-TPE-002", retrievedMap.get("tenantId"));
    }
}