package com.commerceai.order;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class MonitorAlerts {
    private final JdbcTemplate jdbc;
    private final MonitorNotifications notifications;

    MonitorAlerts(JdbcTemplate jdbc, MonitorNotifications notifications) {
        this.jdbc = jdbc;
        this.notifications = notifications;
    }

    @Transactional
    void record(String shop, String category, List<Finding> findings, Set<String> unknown, boolean notifyRecovery) {
        jdbc.update("INSERT IGNORE INTO monitor_run (shop_id) VALUES (?)", shop);
        jdbc.queryForObject("SELECT shop_id FROM monitor_run WHERE shop_id = ? FOR UPDATE", String.class, shop);
        var existing = new LinkedHashMap<String, State>();
        jdbc.query("""
                SELECT alert_key, severity, title, detail, route, status, streak FROM monitor_alert_state
                WHERE shop_id = ? AND category = ? AND status IN ('pending', 'active') ORDER BY alert_key
                """, row -> {
            String key = row.getString(1);
            existing.put(key, new State(new Finding(key, row.getString(2), row.getString(3), row.getString(4),
                    row.getString(5), 1), row.getString(6), row.getInt(7)));
        }, shop, category);
        List<Finding> opened = new ArrayList<>();
        List<Finding> recovered = new ArrayList<>();
        for (Finding finding : findings) {
            State prior = existing.remove(finding.key());
            boolean active = prior != null && "active".equals(prior.status());
            int streak = prior == null ? 1 : Math.min(prior.streak() + 1, finding.threshold());
            String status = active || streak >= finding.threshold() ? "active" : "pending";
            if (!active && "active".equals(status)) opened.add(finding);
            if (prior == null || !prior.status().equals(status) || prior.streak() != streak
                    || !prior.finding().sameMessage(finding)) {
                jdbc.update("""
                        INSERT INTO monitor_alert_state (shop_id, alert_key, category, severity, title, detail, route, status, streak)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) AS sample
                        ON DUPLICATE KEY UPDATE severity = sample.severity, title = sample.title, detail = sample.detail,
                            route = sample.route, status = sample.status, streak = sample.streak, updated_at = CURRENT_TIMESTAMP(6)
                        """, shop, finding.key(), category, finding.severity(), finding.title(), finding.detail(), finding.route(), status, streak);
            }
        }
        for (Map.Entry<String, State> entry : existing.entrySet()) {
            if (unknown.contains(entry.getKey())) continue;
            boolean active = "active".equals(entry.getValue().status());
            if (active) {
                jdbc.update("""
                        UPDATE monitor_alert_state SET status = 'resolved', streak = 0, updated_at = CURRENT_TIMESTAMP(6)
                        WHERE shop_id = ? AND alert_key = ?
                        """, shop, entry.getKey());
                recovered.add(entry.getValue().finding());
            } else {
                jdbc.update("DELETE FROM monitor_alert_state WHERE shop_id = ? AND alert_key = ?", shop, entry.getKey());
            }
        }
        if (!opened.isEmpty()) queueSummary(shop, category, opened, false);
        if (notifyRecovery && !recovered.isEmpty()) queueSummary(shop, category, recovered, true);
    }

    private void queueSummary(String shop, String category, List<Finding> findings, boolean recovered) {
        Finding first = findings.getFirst();
        boolean single = findings.size() == 1;
        List<String> lines = findings.stream().limit(5).map(Finding::detail).toList();
        String detail = (recovered ? "以下告警已解除\n" : "") + String.join("\n", lines);
        if (findings.size() > lines.size()) detail += "\n另有 " + (findings.size() - lines.size()) + " 项，打开监控中台查看。";
        String color = recovered ? "green" : findings.stream().anyMatch(finding -> "critical".equals(finding.severity())) ? "red" : "orange";
        String title = "星河商城" + (recovered ? "已恢复 · " : "告警 · ") + (single ? first.title() : findings.size() + " 项巡检变化");
        notifications.enqueue(shop, title, detail, single ? first.route() : "digital/monitor", color, category);
    }

    List<Alert> recent(String shop) {
        return jdbc.query("""
                SELECT alert_key, category, severity, title, detail, route, status, updated_at FROM monitor_alert_state
                WHERE shop_id = ? AND status <> 'pending'
                ORDER BY (status = 'active') DESC, updated_at DESC, alert_key LIMIT 40
                """, (row, index) -> new Alert(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                row.getString(5), row.getString(6), row.getString(7), row.getTimestamp(8).toInstant()), shop);
    }

    int activeCount(String shop) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM monitor_alert_state WHERE shop_id = ? AND status = 'active'", Integer.class, shop);
    }

    record Finding(String key, String severity, String title, String detail, String route, int threshold) {
        boolean sameMessage(Finding other) {
            return severity.equals(other.severity) && title.equals(other.title) && detail.equals(other.detail) && route.equals(other.route);
        }
    }
    record Alert(String key, String category, String severity, String title, String detail, String route, String status, Instant updatedAt) {}
    private record State(Finding finding, String status, int streak) {}
}
