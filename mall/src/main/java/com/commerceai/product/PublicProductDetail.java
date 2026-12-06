package com.commerceai.product;

import java.time.Instant;
import java.util.List;

public record PublicProductDetail(String id, String name, int priceCents, int stock, boolean published,
                                  String imageUrl, String description, Instant updatedAt, List<Variant> variants,
                                  String productType, String categoryName, String warrantyTag, String usageGuide,
                                  boolean paymentAvailable, boolean sellable) {
    static PublicProductDetail from(Product product, java.util.function.Predicate<ProductVariant> hasPayment) {
        var variants = product.variants() == null ? List.<Variant>of()
                : product.variants().stream().map(variant -> Variant.from(variant, hasPayment.test(variant))).toList();
        boolean digital = "digital".equals(product.productType());
        return new PublicProductDetail(product.id(), product.name(), product.priceCents(), product.stock(),
                product.published(), product.imageUrl(), product.description(), product.updatedAt(),
                variants,
                product.productType(), product.categoryName(),
                product.warrantyTag(), product.usageGuide(), !digital || variants.stream().anyMatch(Variant::paymentAvailable),
                product.stock() > 0 && (!digital || variants.stream().anyMatch(Variant::sellable)));
    }

    public record Variant(String id, String name, int priceCents, int stock, String imageUrl, String warrantyTag,
                          String badgeText, String deliveryKind, String buyerFieldsJson, boolean paymentAvailable, boolean sellable) {
        static Variant from(ProductVariant variant, boolean paymentAvailable) {
            return new Variant(variant.id(), variant.name(), variant.priceCents(), variant.stock(), variant.imageUrl(),
                    variant.warrantyTag(), variant.badgeText(), variant.deliveryKind(), variant.buyerFieldsJson(), paymentAvailable, variant.stock() > 0 && paymentAvailable);
        }
    }
}
