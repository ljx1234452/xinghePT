package com.commerceai.order;

import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import static com.commerceai.order.MonitorAlerts.Finding;

@Service
class ShopMonitor {
    private static final Logger LOG = LoggerFactory.getLogger(ShopMonitor.class);
    private static final String MONITOR_ROUTE = "digital/monitor";
    private final JdbcTemplate jdbc;
    private final MonitorUpstream upstream;
    private final DigitalShopSettings settings;
    private final MonitorBusinessChecks business;
    private final MonitorAlerts alerts;
    private final MonitorNotifications notifications;
    private final boolean scheduled;
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Instant> manualAt = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofVirtual().name("shop-monitor-", 0).factory());

    ShopMonitor(JdbcTemplate jdbc, MonitorUpstream upstream, DigitalShopSettings settings, MonitorBusinessChecks business,
                MonitorAlerts alerts, MonitorNotifications notifications, @Value("${xinghe.monitor.scheduled-enabled:true}") boolean scheduled) {
        this.jdbc = jdbc;
        this.upstream = upstream;
        this.settings = settings;
        this.business = business;
        this.alerts = alerts;
        this.notifications = notifications;
        this.scheduled = scheduled;
    }

    @Scheduled(initialDelay = 8000, fixedDelay = 300_000)
    void schedule() {
        if (!scheduled) return;
        var shops = jdbc.queryForList("""
                SELECT s.id FROM platform_shop s LEFT JOIN monitor_run m ON m.shop_id = s.id WHERE s.enabled = TRUE
                ORDER BY m.checked_at, s.id LIMIT 32
                """, String.class);
        for (String shop : shops) submit(shop, false);
    }

    void checkNow(String shop) { submit(shop, true); }

    private void submit(String shop, boolean manual) {
        if (!running.add(shop)) return;
        Instant now = Instant.now();
        if (manual) {
            Instant last = manualAt.get(shop);
            if (last != null && last.plusSeconds(30).isAfter(now)) {
                running.remove(shop);
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
                        "距上次手动巡检不足 30 秒，请稍后再试");
            }
            manualAt.put(shop, now);
        }
        try {
            worker.execute(() -> {
                try {
                    run(shop, !manual);
                } catch (RuntimeException error) {
                    LOG.warn("Shop monitor check failed for {} ({})", shop, error.getClass().getSimpleName());
                } finally {
                    running.remove(shop);
                }
            });
        } catch (RejectedExecutionException error) {
            running.remove(shop);
            if (manual) {
                manualAt.remove(shop, now);
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "巡检任务较多，请稍后再试");
            }
        }
    }

    void run(String shop, boolean updateStoreStock) {
        business.check(shop);
        if (upstream.inspect(shop, updateStoreStock)) checkUpstream(shop);
        jdbc.update("""
                INSERT INTO monitor_run (shop_id, checked_at) VALUES (?, CURRENT_TIMESTAMP(6)) AS sample
                ON DUPLICATE KEY UPDATE checked_at = sample.checked_at
                """, shop);
    }

    private void checkUpstream(String shop) {
        var connection = upstream.connection(shop);
        boolean online = Boolean.TRUE.equals(connection.ok());
        var health = online ? List.<Finding>of() : List.of(new Finding("upstream:connect", "critical", "上游连接异常",
                "认证或余额查询连续失败，请检查上游配置和服务状态。", MONITOR_ROUTE, 2));
        alerts.record(shop, "upstream", health, Set.of(), true);

        long threshold = settings.get(shop).lowBalanceThresholdCents();
        var balance = online && connection.balanceCents() != null && connection.balanceCents() < threshold
                ? List.of(new Finding("upstream:balance", "warning", "上游余额偏低",
                    "当前余额 ¥" + BigDecimal.valueOf(connection.balanceCents(), 2), MONITOR_ROUTE, 1)) : List.<Finding>of();
        alerts.record(shop, "balance", balance, online ? Set.of() : Set.of("upstream:balance"), true);

        var inventory = upstream.inventory(shop);
        long stale = inventory.stream().filter(item -> item.checked() && !item.fresh()).count();
        var staleFindings = online && stale > 0 ? List.of(new Finding("upstream:inventory", "warning", "上游库存数据过期",
                stale + " 个在售规格未取得近期库存结果，保留上次成功值。", MONITOR_ROUTE, 2)) : List.<Finding>of();
        alerts.record(shop, "inventory", staleFindings, online ? Set.of() : Set.of("upstream:inventory"), true);

        List<Finding> soldOut = new ArrayList<>();
        Set<String> unknown = new HashSet<>();
        for (var item : inventory) {
            String key = "upstream_stock:" + item.variant();
            if (!item.fresh()) unknown.add(key);
            else if (item.count() != null && item.count() == 0) soldOut.add(new Finding(key, "warning", "上游断货",
                    item.name() + " · 上游库存 0", "products/" + item.product() + "/edit", 1));
        }
        alerts.record(shop, "stock", soldOut, unknown, true);
    }

    Overview overview(String shop) {
        Instant checkedAt = jdbc.query("SELECT checked_at FROM monitor_run WHERE shop_id = ? AND checked_at IS NOT NULL",
                (row, index) -> row.getTimestamp(1).toInstant(), shop).stream().findFirst().orElse(null);
        boolean enabled = upstream.enabled(shop);
        var inventory = enabled ? upstream.inventory(shop) : List.<MonitorUpstream.Inventory>of();
        var connection = enabled ? upstream.connection(shop) : null;
        var status = new Upstream(enabled, connection, inventory.size(), inventory.stream().filter(MonitorUpstream.Inventory::fresh).count(),
                inventory.stream().filter(item -> item.checked() && !item.fresh()).count());
        return new Overview(checkedAt, running.contains(shop), status, business.pendingOrders(shop), alerts.activeCount(shop),
                alerts.recent(shop), notifications.recent(shop), notifications.enabled(), settings.notifyWebhook(shop) != null);
    }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    record Upstream(boolean enabled, MonitorUpstream.Connection connection, int boundVariants, long freshVariants, long staleVariants) {}
    record Overview(Instant checkedAt, boolean running, Upstream upstream, MonitorBusinessChecks.PendingOrders orders,
                    int activeAlerts, List<MonitorAlerts.Alert> alerts, List<MonitorNotifications.Delivery> notifications,
                    boolean webhookEnabled, boolean webhookConfigured) {}
}
