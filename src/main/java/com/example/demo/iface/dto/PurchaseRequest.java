package com.example.demo.iface.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * <b>[Web DTO] 搶購請求參數</b>
 */
public record PurchaseRequest(
        @NotBlank(message = "使用者 ID 不能為空")
        String userId,
        
        @NotBlank(message = "商品 ID 不能為空")
        String productId
) {}