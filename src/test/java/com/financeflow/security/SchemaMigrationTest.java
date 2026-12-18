package com.financeflow.security;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class SchemaMigrationTest {
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void bundledH2IsVerifiedByFlywayAndHistoryIsChecked(CapturedOutput output) throws Exception {
        String url = "jdbc:h2:mem:compatibility_" + UUID.randomUUID();
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var sql = connection.createStatement()) {
            var flyway = Flyway.configure().dataSource(url, "sa", "").load();
            assertThat(flyway.migrate().migrationsExecuted).isPositive();
            flyway.validate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(output.getAll()).contains("jdbc:h2:")
                    .doesNotContain("latest verified version of H2", "newer than the version Flyway");

            // Simulate a changed migration in this disposable history only.
            assertThat(sql.executeUpdate("""
                    UPDATE "flyway_schema_history" SET "checksum" = "checksum" + 1 WHERE "version" = '1'
                    """)).isOne();
            assertThatThrownBy(flyway::validate).isInstanceOf(FlywayException.class)
                    .hasMessageMatching("(?is).*checksum.*");
        }
    }

    @Test void explicitBaselinePreservesLegacyDataAcrossRestarts(@TempDir Path directory) throws Exception {
        String url = "jdbc:h2:file:" + directory.resolve("legacy").toAbsolutePath();
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            // Create a known V1 schema without any Flyway history, as in an existing installation.
            ScriptUtils.executeSqlScript(connection,
                new ClassPathResource("db/migration/V1__legacy_transaction_schema.sql"));
            sql.executeUpdate("""
                INSERT INTO transactions (description, transaction_value, category, created_at)
                VALUES ('original', 12.34, 'TEST', TIMESTAMP '2024-01-02 10:30:00')
                """);
        }

        Flyway migration = Flyway.configure().dataSource(url, "sa", "").baselineVersion("1").load();
        assertThatThrownBy(migration::migrate).isInstanceOf(FlywayException.class);
        migration.baseline();
        assertThat(migration.migrate().migrationsExecuted).isEqualTo(4);

        Flyway restarted = Flyway.configure().dataSource(url, "sa", "").load();
        assertThat(restarted.migrate().migrationsExecuted).isZero();
        restarted.validate();
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            var legacy = sql.executeQuery("SELECT * FROM transactions");
            assertThat(legacy.next()).isTrue();
            assertThat(legacy.getLong("id")).isEqualTo(1L);
            assertThat(legacy.getString("description")).isEqualTo("original");
            assertThat(legacy.getBigDecimal("transaction_value")).isEqualByComparingTo("12.34");
            assertThat(legacy.getString("category")).isEqualTo("TEST");
            assertThat(legacy.getTimestamp("created_at").toLocalDateTime()).isEqualTo("2024-01-02T10:30:00");
            assertThat(legacy.getObject("owner_id")).isNull();
            assertThat(legacy.getObject("retry_key_hash")).isNull();
            assertThat(legacy.getObject("retry_channel")).isNull();
            assertThat(legacy.next()).isFalse();
        }
    }

    @Test void v3PreservesMultiplePurchasesWithoutRetryKeysForTheSameOwner(@TempDir Path directory) throws Exception {
        String url = "jdbc:h2:file:" + directory.resolve("owned").toAbsolutePath();
        Flyway.configure().dataSource(url, "sa", "").target("2").load().migrate();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        UUID owner = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO auth_principals (id, username, role, active, created_at)
            VALUES (?, 'owner', 'USER', TRUE, CURRENT_TIMESTAMP)
            """, owner);
        jdbc.update("""
            INSERT INTO transactions (description, transaction_value, category, created_at, owner_id)
            VALUES ('first', 12.34, 'FOOD', TIMESTAMP '2024-01-02 10:30:00.123456', ?),
                   ('second', 56.78, 'BOOKS', TIMESTAMP '2024-02-03 11:45:00', ?)
            """, owner, owner);
        var original = jdbc.queryForList("SELECT * FROM transactions ORDER BY id");
        assertThat(original).hasSize(2);

        var migration = Flyway.configure().dataSource(url, "sa", "").target("3").load().migrate();
        assertThat(migration.migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForList("""
            SELECT id, description, transaction_value, category, created_at, owner_id
            FROM transactions WHERE retry_key_hash IS NULL AND retry_channel IS NULL ORDER BY id
            """)).isEqualTo(original);
    }

    @Test void v4PreservesV3RequestsAndOnlyBackfillsExistingDecisions(@TempDir Path directory) {
        String url = "jdbc:h2:file:" + directory.resolve("requests").toAbsolutePath();
        Flyway.configure().dataSource(url, "sa", "").target("3").load().migrate();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        UUID reviewer = UUID.randomUUID();
        UUID pending = UUID.randomUUID();
        UUID deferred = UUID.randomUUID();
        UUID ready = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO auth_principals (id, username, role, active, created_at) VALUES
            (?, 'admin', 'ADMIN', TRUE, CURRENT_TIMESTAMP), (?, 'one', 'USER', TRUE, CURRENT_TIMESTAMP),
            (?, 'two', 'USER', TRUE, CURRENT_TIMESTAMP), (?, 'three', 'USER', TRUE, CURRENT_TIMESTAMP)
            """, reviewer, pending, deferred, ready);
        jdbc.update("""
            INSERT INTO erasure_requests (id, owner_id, requested_at, status, reviewed_by, reviewed_at, review_on)
            VALUES (RANDOM_UUID(), ?, CURRENT_TIMESTAMP, 'PENDING', NULL, NULL, NULL),
                   (RANDOM_UUID(), ?, '2025-02-01 10:00:00+00', 'DEFERRED', ?, '2025-02-02 12:30:00.123456-03', '2025-03-02'),
                   (RANDOM_UUID(), ?, '2025-04-05 08:00:00+00', 'READY_FOR_MANUAL_ERASURE', ?, '2025-04-06 15:30:00+00', NULL)
            """, pending, deferred, reviewer, ready, reviewer);
        var requests = jdbc.queryForList("SELECT * FROM erasure_requests ORDER BY id");
        var decisions = jdbc.queryForList("""
            SELECT id AS request_id, status, reviewed_by, reviewed_at, review_on
            FROM erasure_requests WHERE reviewed_at IS NOT NULL ORDER BY id
            """);
        assertThat(decisions).hasSize(2);

        var migration = Flyway.configure().dataSource(url, "sa", "").target("4").load().migrate();
        assertThat(migration.migrationsExecuted).isOne();
        assertThat(jdbc.queryForList("""
            SELECT id, owner_id, requested_at, status, reviewed_by, reviewed_at, review_on
            FROM erasure_requests ORDER BY id
            """)).isEqualTo(requests);
        assertThat(jdbc.queryForList("SELECT review_version FROM erasure_requests WHERE owner_id = ?", Long.class, pending))
                .containsExactly(0L);
        assertThat(jdbc.queryForList("SELECT review_version FROM erasure_requests WHERE status <> 'PENDING'", Long.class))
                .containsExactly(1L, 1L);
        assertThat(jdbc.queryForList("""
            SELECT request_id, status, reviewed_by, reviewed_at, review_on FROM erasure_review_history ORDER BY request_id
            """)).isEqualTo(decisions);

        String next = """
            INSERT INTO erasure_review_history (request_id, review_version, status, reviewed_by, reviewed_at, review_on)
            SELECT id, 2, 'READY_FOR_MANUAL_ERASURE', ?, CURRENT_TIMESTAMP, NULL
            FROM erasure_requests WHERE owner_id = ?
            """;
        assertThat(jdbc.update(next, reviewer, deferred)).isOne();
        assertThat(jdbc.queryForList("SELECT review_version FROM erasure_review_history ORDER BY review_version", Long.class))
                .containsExactly(1L, 1L, 2L);
        assertThatThrownBy(() -> jdbc.update(next, reviewer, deferred)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE erasure_requests SET review_version = 1 WHERE owner_id = ?", pending))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE erasure_review_history SET review_on = NULL WHERE status = 'DEFERRED'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void v5StartsWithNoPendingWorkAndRequiresOneValidChannelPerPurchase() throws Exception {
        String url = "jdbc:h2:mem:outbox_" + UUID.randomUUID();
        try (var connection = DriverManager.getConnection(url, "sa", "")) {
            Flyway.configure().dataSource(url, "sa", "").target("4").load().migrate();
            var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
            jdbc.update("""
                    INSERT INTO transactions (description, transaction_value, category, created_at)
                    VALUES ('old', 1, 'TEST', CURRENT_TIMESTAMP)
                    """);
            var original = jdbc.queryForList("SELECT * FROM transactions");
            var migration = Flyway.configure().dataSource(url, "sa", "").load();
            assertThat(migration.migrate().migrationsExecuted).isOne();
            assertThat(jdbc.queryForList("SELECT * FROM transactions")).isEqualTo(original);
            assertThat(jdbc.queryForList("SELECT * FROM notification_outbox")).isEmpty();
            String insert = "INSERT INTO notification_outbox (transaction_id, channel) VALUES (?, ?)";
            assertThatThrownBy(() -> jdbc.update(insert, 999, "EMAIL")).isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> jdbc.update(insert, 1, "UNKNOWN")).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(jdbc.update(insert, 1, "EMAIL")).isOne();
            assertThatThrownBy(() -> jdbc.update(insert, 1, "SMS")).isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> jdbc.update("UPDATE notification_outbox SET attempts = -1"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(migration.migrate().migrationsExecuted).isZero();
            assertThat(jdbc.queryForObject("SELECT attempts FROM notification_outbox", Long.class)).isZero();
        }
    }

    @Test void freshDatabaseAndManagedLegacyMigrationPreserveQuarantine() throws Exception {
        String url = "jdbc:h2:mem:migration-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").target("1").load().migrate();
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            sql.execute("INSERT INTO transactions (description,transaction_value,category,created_at) VALUES ('legacy',10,'TEST',CURRENT_TIMESTAMP)");
        }
        Flyway.configure().dataSource(url, "sa", "").load().migrate();
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            var result = sql.executeQuery("SELECT COUNT(*) FROM transactions WHERE owner_id IS NULL AND description = 'legacy'");
            assertThat(result.next()).isTrue();
            assertThat(result.getInt(1)).isEqualTo(1);
            assertThatThrownBy(() -> sql.execute("INSERT INTO transactions (description,transaction_value,category,created_at,owner_id) VALUES ('bad-owner',1,'TEST',CURRENT_TIMESTAMP,RANDOM_UUID())"))
                .isInstanceOf(java.sql.SQLException.class);
        }
    }
    @Test void untrackedLegacySchemaDoesNotAutomaticallyBaselineOrModifyData() throws Exception {
        String url = "jdbc:h2:mem:untracked-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE transactions (id BIGINT PRIMARY KEY, description VARCHAR(255))");
            sql.execute("INSERT INTO transactions VALUES (1, 'preserve-me')");
        }
        assertThatThrownBy(() -> Flyway.configure().dataSource(url, "sa", "").load().migrate())
            .isInstanceOf(FlywayException.class);
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            var result = sql.executeQuery("SELECT description FROM transactions WHERE id = 1");
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualTo("preserve-me");
            assertThatThrownBy(() -> sql.executeQuery("SELECT * FROM auth_principals")).isInstanceOf(java.sql.SQLException.class);
        }
    }
}
