package com.commerceai.order;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static com.commerceai.order.DigitalOrders.conflict;
import static com.commerceai.order.DigitalShopSettings.bad;

@Service
class LocalCardInventory {
    private static final Logger LOG = LoggerFactory.getLogger(LocalCardInventory.class);
    static final String SHARED_VARIANT = "__shared__";
    static final int MAX_LIST_SIZE = 500;
    static final int MAX_BATCH_IDS = 500;
    static final int MIN_FRAGMENT_QUERY_LENGTH = 2;
    static final int MAX_FRAGMENT_QUERY_LENGTH = 64;
    static final int SECRET_LIMIT_PER_MINUTE = 30;
    static final int SEARCH_LIMIT_PER_MINUTE = 30;
    private static final int FRAGMENT_QUERY_TIMEOUT_SECONDS = 3;
    private static final int DEADLOCK_MAX_ATTEMPTS = 3;
    private static final Set<String> VALID_STATUSES = Set.of("available", "reserved", "sold");
    private static final Pattern COMPOSITE_SPLIT = Pattern.compile("(?:----|\\||\\s+)");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    private final JdbcTemplate jdbc;
    private final DigitalOrderStore stock;
    private final TransactionTemplate tx;
    private final MinuteLimiter secretLimiter = new MinuteLimiter(Clock.systemUTC());
    private final MinuteLimiter searchLimiter = new MinuteLimiter(Clock.systemUTC());

    LocalCardInventory(JdbcTemplate jdbc, DigitalOrderStore stock, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.stock = stock;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    CardPage list(String shop, String productId, String variantId, String status) {
        Filter filter = parseFilter(productId, variantId, status);
        var sql = new StringBuilder("""
                SELECT id, product_id, variant_id, secret_text, status, order_number, created_at, reserved_at, sold_at
                FROM local_card_key WHERE shop_id = ?
                """);
        var params = new ArrayList<Object>();
        params.add(shop);
        appendFilter(sql, params, filter);
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ").append(MAX_LIST_SIZE + 1);
        List<Entry> rows = queryEntries(sql.toString(), params, 0);
        return toPage(rows);
    }

    CardPage query(String shop, QueryRequest request) {
        String productId = request == null ? null : request.productId();
        String variantId = request == null ? null : request.variantId();
        String status = request == null ? null : request.status();
        Filter filter = parseFilter(productId, variantId, status);
        String q = request == null || request.query() == null ? "" : request.query().strip();
        if (q.isEmpty()) {
            return list(shop, productId, variantId, status);
        }

        // 1. Exact order number match (UUID format)
        if (isUuid(q)) {
            var sql = new StringBuilder("""
                    SELECT id, product_id, variant_id, secret_text, status, order_number, created_at, reserved_at, sold_at
                    FROM local_card_key WHERE shop_id = ? AND order_number = ?
                    """);
            var params = new ArrayList<Object>();
            params.add(shop);
            params.add(q);
            appendFilter(sql, params, filter);
            sql.append(" ORDER BY created_at DESC, id DESC LIMIT ").append(MAX_LIST_SIZE + 1);
            List<Entry> exactOrder = queryEntries(sql.toString(), params, 0);
            if (!exactOrder.isEmpty()) return toPage(exactOrder);
        }

        // 2. Exact whole-card SHA-256 index match (local_card_secret_idx)
        String secretHash = sha256Hex(q);
        {
            var sql = new StringBuilder("""
                    SELECT id, product_id, variant_id, secret_text, status, order_number, created_at, reserved_at, sold_at
                    FROM local_card_key WHERE shop_id = ? AND secret_hash = ?
                    """);
            var params = new ArrayList<Object>();
            params.add(shop);
            params.add(secretHash);
            appendFilter(sql, params, filter);
            sql.append(" ORDER BY created_at DESC, id DESC LIMIT ").append(MAX_LIST_SIZE + 1);
            List<Entry> exactHash = queryEntries(sql.toString(), params, 0);
            if (!exactHash.isEmpty()) return toPage(exactHash);
        }

        // 3. Fragment search: requires productId, length 2..64, per-shop rate limit, query timeout & ESCAPE
        if (filter.productId() == null) {
            throw bad("片段搜索请先选择数字商品");
        }
        if (q.length() < MIN_FRAGMENT_QUERY_LENGTH || q.length() > MAX_FRAGMENT_QUERY_LENGTH) {
            throw bad("搜索关键词长度需为 2 至 64 个字符");
        }
        if (!searchLimiter.tryAcquire(shop, SEARCH_LIMIT_PER_MINUTE)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "搜索过于频繁，请稍后再试");
        }

        var sql = new StringBuilder("""
                SELECT id, product_id, variant_id, secret_text, status, order_number, created_at, reserved_at, sold_at
                FROM local_card_key WHERE shop_id = ?
                """);
        var params = new ArrayList<Object>();
        params.add(shop);
        appendFilter(sql, params, filter);
        sql.append(" AND secret_text LIKE ? ESCAPE '\\\\' ORDER BY created_at DESC, id DESC LIMIT ")
                .append(MAX_LIST_SIZE + 1);
        params.add(escapeLike(q));

        try {
            return toPage(queryEntries(sql.toString(), params, FRAGMENT_QUERY_TIMEOUT_SECONDS));
        } catch (DataAccessException error) {
            LOG.warn("merchant_card_fragment_search_failed shop={} productId={}", shop, filter.productId());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "搜索超时或暂不可用，请缩小筛选范围后重试");
        }
    }

    SecretView secret(String shop, String operator, String rawId) {
        String id = DigitalOrders.uuid(rawId, "卡密编号");
        if (!secretLimiter.tryAcquire(shop, SECRET_LIMIT_PER_MINUTE)) {
            LOG.info("merchant_card_secret_view operator={} shop={} cardId={} outcome=rate_limited", operator, shop, id);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "查看明文过于频繁，请稍后再试");
        }
        var found = jdbc.query("SELECT id, secret_text FROM local_card_key WHERE id = ? AND shop_id = ?",
                (row, index) -> new SecretView(row.getString(1), row.getString(2)), id, shop).stream().findFirst();
        if (found.isEmpty()) {
            LOG.info("merchant_card_secret_view operator={} shop={} cardId={} outcome=not_found", operator, shop, id);
            throw DigitalOrders.notFound();
        }
        LOG.info("merchant_card_secret_view operator={} shop={} cardId={} outcome=ok", operator, shop, id);
        return found.get();
    }

    @Transactional
    int add(String shop, Import request) {
        String product = DigitalOrders.uuid(request.productId(), "商品编号");
        String variant = request.variantId() == null || request.variantId().isBlank() ? null
                : DigitalOrders.uuid(request.variantId(), "规格编号");
        var selected = jdbc.queryForList("SELECT id FROM product WHERE tenant_id = ? AND id = ? AND product_type = 'digital' FOR UPDATE",
                shop, product);
        if (selected.isEmpty()) throw DigitalOrders.notFound();
        if (variant != null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM product_variant WHERE product_id = ? AND id = ? AND delivery_kind = 'card_secret')
                """, Boolean.class, product, variant))) throw bad("请选择支持卡密交付的规格");
        String text = DigitalShopSettings.text(request.cards(), 250_000, "卡密列表");
        var cards = Arrays.stream(text.split("\\R")).map(String::strip).filter(value -> !value.isEmpty()).toList();
        if (cards.isEmpty() || cards.size() > 500) throw bad("每次导入 1 至 500 条卡密");
        if (cards.stream().anyMatch(value -> value.length() > 2000)) throw bad("每条卡密最多 2000 字符");
        if (cards.stream().distinct().count() != cards.size()) throw bad("导入列表中存在重复卡密");
        try {
            jdbc.batchUpdate("""
                    INSERT INTO local_card_key (id, shop_id, product_id, variant_id, secret_text) VALUES (?, ?, ?, ?, ?)
                    """, cards.stream().map(value -> new Object[]{UUID.randomUUID().toString(), shop, product, variant, value}).toList());
        } catch (DuplicateKeyException error) {
            throw conflict("卡密已在本店导入，请核对后重试");
        }
        stock.recalculateProduct(shop, product);
        return cards.size();
    }

    void delete(String shop, String rawId) {
        String id = DigitalOrders.uuid(rawId, "卡密编号");
        executeWithDeadlockRetry(() -> tx.execute(ignored -> {
            String target = jdbc.query("SELECT product_id FROM local_card_key WHERE id = ? AND shop_id = ?",
                    (row, index) -> row.getString(1), id, shop).stream().findFirst().orElseThrow(DigitalOrders::notFound);
            if (!stock.lockProduct(shop, target)) throw DigitalOrders.notFound();
            var current = jdbc.query("""
                    SELECT variant_id, status FROM local_card_key
                    WHERE id = ? AND shop_id = ? AND product_id = ? FOR UPDATE
                    """, (row, index) -> new LockedCard(id, row.getString(1), row.getString(2)), id, shop, target)
                    .stream().findFirst().orElseThrow(DigitalOrders::notFound);
            if (!"available".equals(current.status())) {
                throw conflict("该卡密不可删除");
            }
            if (current.variantId() != null) {
                int exclusiveAvailable = countAvailableExclusive(shop, target, current.variantId());
                int legacyExclusive = stock.legacyLocalReserved(shop, target, current.variantId());
                if (exclusiveAvailable - legacyExclusive <= 0) {
                    throw conflict("该卡密受历史订单库存占位保护，暂不可删除");
                }
            } else {
                int sharedAvailable = countAvailableShared(shop, target);
                int legacyShared = stock.legacyLocalSharedReserved(shop, target);
                if (sharedAvailable - legacyShared <= 0) {
                    throw conflict("该卡密受历史订单库存占位保护，暂不可删除");
                }
            }
            int removed = jdbc.update(
                    "DELETE FROM local_card_key WHERE id = ? AND shop_id = ? AND product_id = ? AND status = 'available'",
                    id, shop, target);
            if (removed == 0) {
                throw conflict("该卡密不可删除");
            }
            stock.recalculateProduct(shop, target);
            return null;
        }));
    }

    BatchDeleteResult deleteBatch(String shop, List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty() || rawIds.size() > MAX_BATCH_IDS) {
            throw bad("每次批量下架需选择 1 至 500 条卡密");
        }
        var validated = new ArrayList<String>(rawIds.size());
        for (String raw : rawIds) {
            validated.add(DigitalOrders.uuid(raw, "卡密编号"));
        }
        List<String> uniqueIds = validated.stream().distinct().toList();
        return executeWithDeadlockRetry(() -> tx.execute(ignored -> deleteBatchInTx(shop, uniqueIds)));
    }

    private BatchDeleteResult deleteBatchInTx(String shop, List<String> uniqueIds) {
        String idPlaceholders = placeholders(uniqueIds.size());
        var productArgs = new ArrayList<Object>(uniqueIds.size() + 1);
        productArgs.add(shop);
        productArgs.addAll(uniqueIds);
        List<String> productIds = jdbc.queryForList(
                "SELECT DISTINCT product_id FROM local_card_key WHERE shop_id = ? AND id IN (" + idPlaceholders + ") ORDER BY product_id ASC",
                String.class, productArgs.toArray());
        if (productIds.isEmpty()) {
            return new BatchDeleteResult(0, uniqueIds.size());
        }

        // Lock all involved products in product_id ASC order before touching any card row.
        var lockedProducts = new ArrayList<String>(productIds.size());
        for (String productId : productIds) {
            if (stock.lockProduct(shop, productId)) {
                lockedProducts.add(productId);
            }
        }

        int totalDeleted = 0;
        for (String productId : lockedProducts) {
            var cardArgs = new ArrayList<Object>(uniqueIds.size() + 2);
            cardArgs.add(shop);
            cardArgs.add(productId);
            cardArgs.addAll(uniqueIds);
            // Re-read candidate cards AFTER acquiring product lock to bypass pre-lock snapshots.
            List<LockedCard> candidates = jdbc.query(
                    "SELECT id, variant_id, status FROM local_card_key WHERE shop_id = ? AND product_id = ? AND id IN ("
                            + idPlaceholders + ") ORDER BY id ASC FOR UPDATE",
                    (row, index) -> new LockedCard(row.getString(1), row.getString(2), row.getString(3)),
                    cardArgs.toArray());

            var sharedCandidates = new ArrayList<String>();
            var exclusiveByVariant = new LinkedHashMap<String, List<String>>();
            for (LockedCard card : candidates) {
                if (!"available".equals(card.status())) continue;
                if (card.variantId() == null) {
                    sharedCandidates.add(card.id());
                } else {
                    exclusiveByVariant.computeIfAbsent(card.variantId(), ignored -> new ArrayList<>()).add(card.id());
                }
            }

            var toDelete = new ArrayList<String>();
            for (var entry : exclusiveByVariant.entrySet()) {
                int exclusiveAvailable = countAvailableExclusive(shop, productId, entry.getKey());
                int legacyExclusive = stock.legacyLocalReserved(shop, productId, entry.getKey());
                int maxDeletable = Math.max(0, exclusiveAvailable - legacyExclusive);
                List<String> ids = entry.getValue();
                for (int i = 0; i < Math.min(ids.size(), maxDeletable); i++) {
                    toDelete.add(ids.get(i));
                }
            }
            if (!sharedCandidates.isEmpty()) {
                int sharedAvailable = countAvailableShared(shop, productId);
                int legacyShared = stock.legacyLocalSharedReserved(shop, productId);
                int maxDeletable = Math.max(0, sharedAvailable - legacyShared);
                for (int i = 0; i < Math.min(sharedCandidates.size(), maxDeletable); i++) {
                    toDelete.add(sharedCandidates.get(i));
                }
            }

            if (!toDelete.isEmpty()) {
                var delArgs = new ArrayList<Object>(toDelete.size() + 2);
                delArgs.add(shop);
                delArgs.add(productId);
                delArgs.addAll(toDelete);
                int removed = jdbc.update(
                        "DELETE FROM local_card_key WHERE shop_id = ? AND product_id = ? AND status = 'available' AND id IN ("
                                + placeholders(toDelete.size()) + ")",
                        delArgs.toArray());
                if (removed > 0) {
                    totalDeleted += removed;
                    stock.recalculateProduct(shop, productId);
                }
            }
        }
        return new BatchDeleteResult(totalDeleted, uniqueIds.size() - totalDeleted);
    }

    private int countAvailableExclusive(String shop, String productId, String variantId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id = ? AND status = 'available'",
                Integer.class, shop, productId, variantId);
        return count == null ? 0 : count;
    }

    private int countAvailableShared(String shop, String productId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id IS NULL AND status = 'available'",
                Integer.class, shop, productId);
        return count == null ? 0 : count;
    }

    private <T> T executeWithDeadlockRetry(Supplier<T> action) {
        for (int attempt = 0; attempt < DEADLOCK_MAX_ATTEMPTS; attempt++) {
            try {
                return action.get();
            } catch (PessimisticLockingFailureException error) {
                if (attempt == DEADLOCK_MAX_ATTEMPTS - 1) {
                    throw conflict("库存并发繁忙，请稍后重试");
                }
            }
        }
        throw conflict("库存并发繁忙，请稍后重试");
    }

    private List<Entry> queryEntries(String sql, List<Object> params, int timeoutSeconds) {
        // Bind directly so JDBC parameter tracing cannot log search keywords.
        return jdbc.query(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql);
            if (timeoutSeconds > 0) ps.setQueryTimeout(timeoutSeconds);
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            return ps;
        }, (row, index) -> mapEntry(row));
    }

    private static Entry mapEntry(ResultSet row) throws SQLException {
        String id = row.getString(1);
        return new Entry(
                id,
                shortId(id),
                row.getString(2),
                row.getString(3),
                safePreview(row.getString(4)),
                row.getString(5),
                row.getString(6),
                row.getTimestamp(7).toInstant(),
                row.getTimestamp(8) == null ? null : row.getTimestamp(8).toInstant(),
                row.getTimestamp(9) == null ? null : row.getTimestamp(9).toInstant());
    }

    private static CardPage toPage(List<Entry> rows) {
        boolean truncated = rows.size() > MAX_LIST_SIZE;
        List<Entry> items = truncated ? List.copyOf(rows.subList(0, MAX_LIST_SIZE)) : List.copyOf(rows);
        int available = 0;
        int reserved = 0;
        int sold = 0;
        for (Entry item : items) {
            if ("available".equals(item.status())) available++;
            else if ("reserved".equals(item.status())) reserved++;
            else if ("sold".equals(item.status())) sold++;
        }
        return new CardPage(items, truncated, new PageCounts(available, reserved, sold, "page"));
    }

    private static Filter parseFilter(String productId, String variantId, String status) {
        String product = productId == null || productId.isBlank() ? null : DigitalOrders.uuid(productId, "商品编号");
        boolean sharedOnly = SHARED_VARIANT.equals(variantId);
        String variant = (variantId == null || variantId.isBlank() || sharedOnly) ? null
                : DigitalOrders.uuid(variantId, "规格编号");
        String normalizedStatus = status == null || status.isBlank() ? null : status.strip();
        if (normalizedStatus != null && !VALID_STATUSES.contains(normalizedStatus)) {
            throw bad("状态筛选无效");
        }
        return new Filter(product, variant, sharedOnly, normalizedStatus);
    }

    private static void appendFilter(StringBuilder sql, List<Object> params, Filter filter) {
        if (filter.productId() != null) {
            sql.append(" AND product_id = ?");
            params.add(filter.productId());
        }
        if (filter.sharedOnly()) {
            sql.append(" AND variant_id IS NULL");
        } else if (filter.variantId() != null) {
            sql.append(" AND variant_id = ?");
            params.add(filter.variantId());
        }
        if (filter.status() != null) {
            sql.append(" AND status = ?");
            params.add(filter.status());
        }
    }

    static String shortId(String id) {
        if (id == null) return "";
        return id.length() >= 8 ? id.substring(0, 8) : id;
    }

    static String safePreview(String raw) {
        if (raw == null || raw.isBlank()) return "****";
        String trimmed = raw.strip();
        String[] parts = COMPOSITE_SPLIT.split(trimmed, 2);
        if (parts.length < 2 || parts[0].isEmpty() || parts[1].isEmpty()) return "****";
        String head = parts[0];
        if (!EMAIL_PATTERN.matcher(head).matches()) return "****";
        int at = head.indexOf('@');
        String local = head.substring(0, at);
        String domain = head.substring(at + 1);
        if (local.length() <= 2) return "***@" + domain;
        if (local.length() <= 4) return local.charAt(0) + "***@" + domain;
        return local.substring(0, 2) + "***" + local.substring(local.length() - 2) + "@" + domain;
    }

    private static String escapeLike(String raw) {
        var sb = new StringBuilder(raw.length() + 8);
        sb.append('%');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' || c == '%' || c == '_') sb.append('\\');
            sb.append(c);
        }
        sb.append('%');
        return sb.toString();
    }

    private static boolean isUuid(String value) {
        if (value == null || value.length() != 36) return false;
        try {
            return UUID.fromString(value).toString().equalsIgnoreCase(value);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    void resetRateLimitsForTest() {
        secretLimiter.reset();
        searchLimiter.reset();
    }

    private static final class MinuteLimiter {
        private static final int MAX_BUCKETS = 4_000;
        private final Clock clock;
        private final Map<String, Integer> counts = new HashMap<>();
        private long window = -1;

        MinuteLimiter(Clock clock) {
            this.clock = clock;
        }

        synchronized boolean tryAcquire(String key, int limit) {
            long minute = clock.millis() / 60_000;
            if (minute > window) {
                window = minute;
                counts.clear();
            }
            int used = counts.getOrDefault(key, 0);
            if (minute < window || used >= limit || (used == 0 && counts.size() >= MAX_BUCKETS)) {
                return false;
            }
            counts.put(key, used + 1);
            return true;
        }

        synchronized void reset() {
            counts.clear();
            window = -1;
        }
    }

    private record Filter(String productId, String variantId, boolean sharedOnly, String status) {}
    private record LockedCard(String id, String variantId, String status) {}

    record Entry(String id, String shortId, String productId, String variantId, String secretPreview,
                 String status, String orderNumber, Instant createdAt, Instant reservedAt, Instant soldAt) {
        @Override public String toString() { return "CardEntry[id=" + id + ",status=" + status + "]"; }
    }

    record PageCounts(int available, int reserved, int sold, String scope) {}

    record CardPage(List<Entry> items, boolean truncated, PageCounts counts) {}

    record QueryRequest(String productId, String variantId, String status, String query) {
        @Override public String toString() { return "CardQuery[protected]"; }
    }

    record SecretView(String id, String secretText) {
        @Override public String toString() { return "CardSecret[id=" + id + ",protected]"; }
    }

    record BatchDeleteRequest(List<String> ids) {
        @Override public String toString() { return "CardBatchDelete[size=" + (ids == null ? 0 : ids.size()) + "]"; }
    }

    record BatchDeleteResult(int deleted, int skipped) {}

    record Import(String productId, String variantId, String cards) {
        @Override public String toString() { return "CardImport[productId=" + productId + "]"; }
    }
}
