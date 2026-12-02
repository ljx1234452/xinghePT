package com.commerceai.product;

/** 商品多规格款式（SKU）领域记录，承载单款独立名称、以分为单位的售价、独立库存及可选款式图。 */
public record ProductVariant(String id, String name, int priceCents, int stock, String imageUrl, String warrantyTag,
                             String badgeText, String deliveryMode, String deliveryKind, String upstreamCode,
                             String upstreamRace, String upstreamSkuJson, String buyerFieldsJson) {
    ProductVariant withImage(String image) {
        return new ProductVariant(id, name, priceCents, stock, image, warrantyTag, badgeText, deliveryMode,
                deliveryKind, upstreamCode, upstreamRace, upstreamSkuJson, buyerFieldsJson);
    }
}
