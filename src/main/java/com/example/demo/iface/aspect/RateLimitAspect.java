package com.example.demo.iface.aspect;

import java.lang.reflect.Method;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.RateLimiterPort;
import com.example.demo.application.shared.exception.RateLimitExceededException;
import com.example.demo.infra.annotation.FlashSaleRateLimit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <b>[AOP] 限流攔截器</b>
 * <p>
 * 攔截帶有 @FlashSaleRateLimit 註解的方法，利用 SpEL 動態解析參數並進行限流檢驗。
 * </p>
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class RateLimitAspect {

	private final RateLimiterPort rateLimiter;

	// SpEL 解析器與參數名稱發現器 (全域只需實例化一次，Thread-safe)
	private final ExpressionParser spelParser = new SpelExpressionParser();
	private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

	/**
	 * 監聽標註 RateLimitAnnotation 的方法或物件
	 */
	@Around("@annotation(rateLimitAnnotation)")
	public Object around(ProceedingJoinPoint joinPoint, FlashSaleRateLimit rateLimitAnnotation) throws Throwable {

		// 1. 透過 SpEL 解析出真實的 Redis Key (例如 ratelimit:api:purchase:USER-HACKER-001)
		String actualKey = generateKeyBySpel(joinPoint, rateLimitAnnotation.keyString());

		// 初始化限流規則
		// 說明：Redisson 底層使用的是 trySetRate，若 Redis 已經有這個 Key 的規則就不會覆蓋，
		// 因此每次 Request 進來都呼叫這行是非常安全且高效的。
		rateLimiter.setupGlobalRateLimit(actualKey, rateLimitAnnotation.permits(), rateLimitAnnotation.interval(),
				rateLimitAnnotation.unit());

		// 2. 呼叫 Port 嘗試獲取令牌
		boolean allowed = rateLimiter.tryAcquire(actualKey);

		if (!allowed) {
			log.warn("❌ 觸發 AOP 限流攔截，拒絕請求。Key: [{}]", actualKey);
			throw new RateLimitExceededException(rateLimitAnnotation.fallbackMessage());
		}

		// 3. 通過限流，繼續執行原本的 Use Case 邏輯
		return joinPoint.proceed();
	}

	/**
	 * <b>核心方法：解析 SpEL 表達式</b>
	 * 
	 * @param joinPoint AOP 切入點
	 * @param spel      SpEL 字串，例如 "'ratelimit:api:purchase:' + #userId"
	 * @return 替換變數後的真實字串，例如 "ratelimit:api:purchase:USER-123"
	 */
	private String generateKeyBySpel(ProceedingJoinPoint joinPoint, String spel) {
		// 取得當前攔截到的方法簽章與傳入的參數值
		MethodSignature signature = (MethodSignature) joinPoint.getSignature();
		Method method = signature.getMethod();
		Object[] args = joinPoint.getArgs();

		// 取得該方法的參數名稱 (例如: ["userId", "productId"])
		String[] paramNames = parameterNameDiscoverer.getParameterNames(method);

		// 準備 SpEL 執行上下文
		EvaluationContext context = new StandardEvaluationContext();

		if (paramNames != null) {
			for (int i = 0; i < paramNames.length; i++) {
				// 將參數名稱與對應的值綁定到 Context 變數中
				// 這樣 SpEL 遇到 #userId 時，就知道要去拿 args[i] 的值
				context.setVariable(paramNames[i], args[i]);
			}
		}

		// 執行解析並要求回傳 String 型別
		return spelParser.parseExpression(spel).getValue(context, String.class);
	}
}