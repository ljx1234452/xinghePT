package com.commerceai.product;

import java.time.Instant;

/** 前台商城公开目录列表项 DTO，同时包含起步价（{@code priceCents}）与最高款式价（{@code maxPriceCents}）供价格区间展示。 */
public record PublicCatalogProduct(String id, String name, int priceCents, int stock, boolean published,
                                   String imageUrl, String description, Instant updatedAt, int maxPriceCents,
                                   String productType, String categoryName, String warrantyTag,
                                   boolean paymentAvailable, boolean sellable) {
    PublicCatalogProduct withAvailability(boolean paymentAvailable, boolean sellable) {
        return new PublicCatalogProduct(id, name, priceCents, stock, published, imageUrl, description, updatedAt,
                maxPriceCents, productType, categoryName, warrantyTag, paymentAvailable, sellable);
    }
}
