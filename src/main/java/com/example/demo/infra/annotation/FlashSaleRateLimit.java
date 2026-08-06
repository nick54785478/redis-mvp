package com.example.demo.infra.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.concurrent.TimeUnit;


@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface FlashSaleRateLimit {

	// SpEL 動態 Key
	String keyString();

	// 限流設定：預設為 1 秒內只能請求 1 次
	long permits() default 1;

	long interval() default 1;

	TimeUnit unit() default TimeUnit.SECONDS;

	String fallbackMessage() default "系統目前擁擠，請稍後再試！";
}