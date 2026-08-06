package com.example.demo.application.port.in;

/**
 * <b>[Application Input Port] 限量商品搶購使用案例</b>
 * <p>
 * 定義前端或外部系統發起搶購行為的統一介面，隔離底層實作細節。
 * </p>
 */
public interface PurchaseLimitedItemUseCase {

    /**
     * 執行限量搶購
     *
     * @param userId    發起搶購的使用者 ID
     * @param productId 欲搶購的商品 ID
     * @return 搶購結果訊息 (實務上這裡可以換成自定義的 Result DTO)
     */
    String purchase(String userId, String productId);
}