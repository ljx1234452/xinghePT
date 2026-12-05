package com.commerceai.order;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** A database-backed lease limits upstream inventory probes across application instances. */
@Component
class UpstreamProbeSlots {
    private final JdbcTemplate jdbc;

    UpstreamProbeSlots(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    Lease acquire() {
        var slots = jdbc.query("""
                SELECT slot_id FROM upstream_probe_slot
                WHERE lease_until IS NULL OR lease_until < CURRENT_TIMESTAMP(6)
                ORDER BY slot_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (row, index) -> row.getInt(1));
        if (slots.isEmpty()) return null;
        int slot = slots.getFirst();
        String token = UUID.randomUUID().toString();
        jdbc.update("UPDATE upstream_probe_slot SET lease_token = ?, lease_until = TIMESTAMPADD(SECOND, 10, CURRENT_TIMESTAMP(6)) WHERE slot_id = ?",
                token, slot);
        return new Lease(slot, token);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void release(Lease lease) {
        if (lease != null) jdbc.update("UPDATE upstream_probe_slot SET lease_token = NULL, lease_until = NULL WHERE slot_id = ? AND lease_token = ?",
                lease.slot(), lease.token());
    }

    record Lease(int slot, String token) {}
}
