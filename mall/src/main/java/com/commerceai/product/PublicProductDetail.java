package com.commerceai.product;

import java.time.Instant;
import java.util.List;

public record PublicProductDetail(String id, String name, int priceCents, int stock, boolean published,
                                  String imageUrl, String description, Instant updatedAt, List<Variant> variants,
                                  String productType, String categoryName, String warrantyTag, String usageGuide) {
    static PublicProductDetail from(Product product) {
        return new PublicProductDetail(product.id(), product.name(), product.priceCents(), product.stock(),
                product.published(), product.imageUrl(), product.description(), product.updatedAt(),
                product.variants() == null ? List.of() : product.variants().stream().map(Variant::from).toList(),
                product.productType(), product.categoryName(),
                product.warrantyTag(), product.usageGuide());
    }

    public record Variant(String id, String name, int priceCents, int stock, String imageUrl, String warrantyTag,
                          String badgeText, String deliveryKind, String buyerFieldsJson) {
        static Variant from(ProductVariant variant) {
            return new Variant(variant.id(), variant.name(), variant.priceCents(), variant.stock(), variant.imageUrl(),
                    variant.warrantyTag(), variant.badgeText(), variant.deliveryKind(), variant.buyerFieldsJson());
        }
    }
}
