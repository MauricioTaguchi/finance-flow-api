package com.financeflow;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductionStorageTest {
    @Test
    void requiresOnePersistentDestinationBeforeOpeningConnections() {
        var env = new MockEnvironment();
        FinanceFlowApplication.verifyStorage(env);
        env.setActiveProfiles("prod");
        reject(env);
        env.setProperty("spring.datasource.driver-class-name", "org.postgresql.Driver");
        env.setProperty("spring.datasource.url", "jdbc:h2:mem:test");
        env.setProperty("spring.datasource.username", "test");
        env.setProperty("spring.datasource.password", "synthetic");
        reject(env);
        env.setProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:1/test");
        FinanceFlowApplication.verifyStorage(env);
        env.setProperty("spring.flyway.url", "jdbc:h2:mem:wrong");
        reject(env);
        env.setProperty("spring.flyway.url", env.getRequiredProperty("spring.datasource.url"));
        env.setProperty("spring.datasource.hikari.jdbc-url", "jdbc:h2:mem:wrong");
        reject(env);
        env.setProperty("spring.datasource.hikari.jdbc-url", env.getRequiredProperty("spring.datasource.url"));
        env.setProperty("spring.datasource.password", " ");
        reject(env);
    }

    private void reject(MockEnvironment env) {
        assertThatThrownBy(() -> FinanceFlowApplication.verifyStorage(env))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("PostgreSQL")
                .hasMessageNotContaining("synthetic");
    }
}
