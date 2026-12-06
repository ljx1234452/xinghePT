package com.commerceai.order;

import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonInclude;

record PublicOrderLookupView(String orderNumber, String status, String productTitle, String variantName,
                             int quantity, long totalCents, Instant createdAt, Instant paidReportedAt,
                             Instant confirmedAt, Instant deliveredAt, boolean canViewSecretWithGuestToken,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String buyerProgress,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Instant nextReplyAt) {}
