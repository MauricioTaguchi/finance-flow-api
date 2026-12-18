package com.financeflow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class FinanceFlowApplication {

    public static void main(String[] args) {
        var app = new SpringApplication(FinanceFlowApplication.class);
        app.addInitializers(context -> verifyStorage(context.getEnvironment()));
        app.run(args);
    }

    // Validate before Flyway or Hibernate can open a connection, even with environment overrides.
    static void verifyStorage(Environment env) {
        if (!env.acceptsProfiles(Profiles.of("prod"))) return;
        String url = env.getProperty("spring.datasource.url", "");
        String poolUrl = env.getProperty("spring.datasource.hikari.jdbc-url", url);
        String migrationUrl = env.getProperty("spring.flyway.url", url);
        if (!url.startsWith("jdbc:postgresql://") || !poolUrl.equals(url) || !migrationUrl.equals(url)
                || !"org.postgresql.Driver".equals(env.getProperty("spring.datasource.driver-class-name"))
                || env.getProperty("spring.datasource.username", "").isBlank()
                || env.getProperty("spring.datasource.password", "").isBlank()) {
            throw new IllegalStateException("O perfil prod exige PostgreSQL com URL, usuário e senha explícitos.");
        }
    }
}
