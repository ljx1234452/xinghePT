package com.commerceai.order;

import java.time.Instant;

record PublicOrderLookupView(String orderNumber, String status, String productTitle, String variantName,
                             int quantity, long totalCents, Instant createdAt, Instant paidReportedAt,
                             Instant confirmedAt, Instant deliveredAt, boolean canViewSecretWithGuestToken) {}
