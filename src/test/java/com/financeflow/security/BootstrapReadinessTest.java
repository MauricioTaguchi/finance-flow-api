package com.financeflow.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.address=127.0.0.1")
class BootstrapReadinessTest {
    private static final String ADMIN = TokenCodec.generate();
    private static final String DATABASE = "jdbc:h2:mem:startup_" + UUID.randomUUID();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE);
        registry.add("app.bootstrap.admin-token", () -> ADMIN);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Probe {
        @Bean
        AtomicBoolean availableAtStartup() {
            return new AtomicBoolean();
        }

        @Bean
        ApplicationListener<WebServerInitializedEvent> checkFirstAdmin(
                AuthPrincipalRepository principals, AtomicBoolean availableAtStartup) {
            return event -> availableAtStartup.set(principals
                    .findByTokenHashAndActiveTrue(TokenCodec.hash(ADMIN))
                    .filter(account -> account.getRole() == PrincipalRole.ADMIN).isPresent());
        }
    }

    @Test
    void administratorIsReadyAsSoonAsTheServerStarts(@Autowired AtomicBoolean availableAtStartup) {
        assertThat(availableAtStartup.get()).isTrue();
    }
}
