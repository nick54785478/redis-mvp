package com.example.demo.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

@Configuration
public class JacksonConfiguration {

	@Bean
	public ObjectMapper objectMapper() {
		ObjectMapper objectMapper = new ObjectMapper();
		// 註冊 JavaTimeModule 支援 Instant、LocalDate 等 Java 8 時間型別序列化
		objectMapper.registerModule(new JavaTimeModule());
		return objectMapper;
	}
}