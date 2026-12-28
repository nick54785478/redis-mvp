package com.example.demo.application.contract.command;

import java.math.BigDecimal;

import com.example.demo.domain.product.aggregate.vo.ProductStatus;

/**
 * <b>[Application Command] 更新商品靜態資訊命令物件</b>
 * <p>
 * 僅承載靜態商品主檔異動欄位，嚴格遵守動靜分離原則，不異動即時庫存。
 * </p>
 *
 * @param productId   商品業務識別碼
 * @param name        新商品名稱
 * @param description 新商品描述
 * @param price       新商品售價
 * @param status      新商品狀態
 */
public record UpdateProductCommand(
		String productId,
		String name,
		String description,
		BigDecimal price,
		ProductStatus status) {
}
