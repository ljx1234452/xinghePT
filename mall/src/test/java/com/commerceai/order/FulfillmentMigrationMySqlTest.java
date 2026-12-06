package com.commerceai.order;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "XINGHE_A007_MIGRATION_HOST", matches = ".+")
class FulfillmentMigrationMySqlTest {
    @TempDir Path legacyMigrations;

    @Test
    void existingV13DatabaseSurvivesV14AndRemainsReadableWithV13Migrations() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:mysql://" + System.getenv("XINGHE_A007_MIGRATION_HOST")
                + ":3306/xinghe_mall_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
                "xinghe_test", System.getenv("XINGHE_TEST_DB_PASSWORD"));
        try (var files = Files.list(Path.of("src/main/resources/db/migration"))) {
            for (Path path : files.filter(file -> file.getFileName().toString().matches("V(?:[1-9]|1[0-3])__.*")).toList()) {
                Files.copy(path, legacyMigrations.resolve(path.getFileName()));
            }
        }
        var legacy = Flyway.configure().dataSource(dataSource).locations("filesystem:" + legacyMigrations).load();
        var current = Flyway.configure().dataSource(dataSource).load();
        var jdbc = new JdbcTemplate(dataSource);
        assertThat(legacy.migrate().targetSchemaVersion).isEqualTo("13");

        String shop = "synthetic-migration";
        String number = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO mall_order (number, shop_id, request_id, status, order_type, total_cents, phone, confirmed_paid_at)
                VALUES (?, ?, ?, 'fulfill_failed', 'digital', 2990, '13800000000', CURRENT_TIMESTAMP(6))
                """, number, shop, UUID.randomUUID().toString());
        jdbc.update("INSERT INTO shop_payment_settings (shop_id, wechat_qr_url) VALUES (?, '/fixture.png')", shop);
        jdbc.update("""
                INSERT INTO monitor_notification (shop_id, title, detail, route, color)
                VALUES (?, 'legacy', 'test fixture', 'digital/orders', 'red'),
                       (?, 'legacy', 'another fixture', 'digital/orders', 'red')
                """, shop, shop);

        assertThat(current.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(current.info().current().getVersion().getVersion()).isEqualTo("14");
        assertThat(jdbc.queryForObject("SELECT total_cents FROM mall_order WHERE number = ?", Long.class, number)).isEqualTo(2990);
        assertThat(jdbc.queryForObject("SELECT wechat_qr_url FROM shop_payment_settings WHERE shop_id = ?", String.class, shop))
                .isEqualTo("/fixture.png");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_notification WHERE shop_id = ? AND event_key IS NULL",
                Long.class, shop)).isEqualTo(2);
        legacy.validate();
        assertThat(legacy.migrate().migrationsExecuted).isZero();
        current.validate();
        assertThat(current.migrate().migrationsExecuted).isZero();
    }
}
