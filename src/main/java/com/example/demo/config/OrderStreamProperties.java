package com.example.demo.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import lombok.Getter;
import lombok.Setter;

/**
 * <b>[Configuration] 秒殺訂單 Redis Stream 消費、補償重試與死信佇列組態</b>
 * <p>
 * 集中管理 Stream Key、Consumer Group、固定實例名稱、PEL 逾時搶佔重試參數與 DLQ 設定，
 * 支援透過 {@code application.properties} 或環境變數覆寫。
 * </p>
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "app.stream.order")
public class OrderStreamProperties {

	@Value("${spring.application.name:redis-module}")
	private String applicationName;

	/** 主訂單事件 Stream Key */
	private String streamKey = "stream:outbound:orders";

	/** 死信佇列（Dead Letter Queue）Stream Key */
	private String dlqStreamKey = "stream:dlq:orders";

	/** 消費者群組名稱 */
	private String groupName = "order-service-group";

	/**
	 * 固定消費者實例名稱（選填）。
	 * 若留空，將自動由 {@code spring.application.name} 與主機／Pod 名稱組合出穩定識別碼，確保重啟可恢復自身 PEL。
	 */
	private String consumerName = "";

	/** 單次拉取或掃描最大批次筆數 */
	private int batchSize = 10;

	/** 主消費迴圈長輪詢阻塞逾時時間 */
	private Duration pollTimeout = Duration.ofSeconds(2);

	/** PEL 訊息被視為逾時可搶佔的最小閒置時間 */
	private Duration claimMinIdleTime = Duration.ofSeconds(30);

	/** 背景補償排程掃描間隔 */
	private Duration claimInterval = Duration.ofSeconds(15);

	/** 最大重試次數（不含首次消費；當 deliveryCount > maxRetries 時轉入死信佇列） */
	private int maxRetries = 3;

	/** 死信 Stream 最大近似保留筆數 */
	private int dlqMaxLen = 10000;

	/** 是否啟用啟動恢復與背景逾時搶佔補償 */
	private boolean recoveryEnabled = true;

	/** 是否於應用啟動完成時自動啟動背景消費迴圈（整合測試可關閉以進行精準手動觸發） */
	private boolean autoStart = true;

	/**
	 * 解析最終使用的穩定 Consumer 名稱（BL-01）
	 *
	 * @return 穩定可預測的 Consumer 識別碼
	 */
	public String resolveConsumerName() {
		if (consumerName != null && !consumerName.isBlank()) {
			return consumerName.trim();
		}
		String host = resolveHostName();
		String app = (applicationName != null && !applicationName.isBlank()) ? applicationName.trim() : "redis-module";
		return (app + "-" + host).replaceAll("[^a-zA-Z0-9._-]", "_");
	}

	private String resolveHostName() {
		String envHost = System.getenv("HOSTNAME");
		if (envHost != null && !envHost.isBlank()) {
			return envHost.trim();
		}
		String winHost = System.getenv("COMPUTERNAME");
		if (winHost != null && !winHost.isBlank()) {
			return winHost.trim();
		}
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (UnknownHostException e) {
			return "local-node";
		}
	}
}
