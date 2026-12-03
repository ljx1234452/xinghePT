package com.commerceai.product;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/**
 * 商家新增或编辑商品的请求载荷。
 * 支持单款模式（必填顶层 {@code price} 与 {@code stock}）与多款式模式（提交 1–20 个 {@code variants}，
 * 顶层售价和库存由服务端自动按款式最低价与总库存汇总），通过 {@link #isPricingComplete()} 保证定价与库存完整性。
 */
public record CreateProductRequest(
        @NotBlank(message = "请输入商品名称")
        @Size(max = 80, message = "商品名称最多 80 个字符")
        String name,

        @DecimalMin(value = "0.01", message = "售价至少为 0.01 元")
        @Digits(integer = 7, fraction = 2, message = "售价最多 7 位整数和 2 位小数")
        BigDecimal price,

        @Min(value = 0, message = "库存不能小于 0")
        Integer stock,

        @NotNull(message = "请选择保存方式")
        Boolean published,

        @Size(max = ProductCover.MAX_URL_LENGTH, message = "封面图片不能超过 1 MB")
        String imageUrl,

        @Size(max = 500, message = "商品简介最多 500 个字符")
        String description,

        @Size(max = 20, message = "一个商品最多可以添加 20 个款式")
        List<@NotNull(message = "款式不能为空") @Valid VariantRequest> variants,
        @Size(max = 16) String productType,
        @Size(max = 40) String categoryName,
        @Size(max = 40) String warrantyTag,
        @Size(max = 50000) String usageGuide,
        @Size(max = 20) String deliveryMode
) {
    public CreateProductRequest {
        if (name != null) name = name.strip();
    }

    public CreateProductRequest(String name, BigDecimal price, Integer stock, Boolean published,
                                String imageUrl, String description) {
        this(name, price, stock, published, imageUrl, description, null);
    }

    public CreateProductRequest(String name, BigDecimal price, Integer stock, Boolean published,
                                String imageUrl, String description, List<VariantRequest> variants) {
        this(name, price, stock, published, imageUrl, description, variants, null, null, null, null, null);
    }

    @AssertTrue(message = "单款商品须填写售价和库存")
    @JsonIgnore
    public boolean isPricingComplete() {
        return variants != null && !variants.isEmpty() || price != null && stock != null;
    }

    public record VariantRequest(
            @Size(max = 36, message = "款式 ID 无效") String id,
            @NotBlank(message = "请输入款式名称")
            @Size(max = 80, message = "款式名称最多 80 个字符") String name,
            @NotNull(message = "请输入款式售价")
            @DecimalMin(value = "0.01", message = "款式售价至少为 0.01 元")
            @Digits(integer = 7, fraction = 2, message = "款式售价最多 7 位整数和 2 位小数") BigDecimal price,
            @NotNull(message = "请输入款式库存")
            @Min(value = 0, message = "款式库存不能小于 0") Integer stock,
            @Size(max = ProductCover.MAX_URL_LENGTH, message = "款式照片不能超过 1 MB") String imageUrl,
            @Size(max = 40) String warrantyTag,
            @Size(max = 24) String badgeText,
            @Size(max = 20) String deliveryMode,
            @Size(max = 20) String deliveryKind,
            @Size(max = 64) String upstreamCode,
            @Size(max = 80) String upstreamRace,
            @Size(max = 4000) String upstreamSkuJson,
            @Size(max = 8000) String buyerFieldsJson
    ) {
        public VariantRequest {
            if (name != null) name = name.strip();
        }

        public VariantRequest(String id, String name, BigDecimal price, Integer stock, String imageUrl) {
            this(id, name, price, stock, imageUrl, null, null, null, null, null, null, null, null);
        }
    }
}
