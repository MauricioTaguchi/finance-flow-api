package com.financeflow.security;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class SchemaMigrationTest {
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
        assertThat(migration.migrate().migrationsExecuted).isEqualTo(2);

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
