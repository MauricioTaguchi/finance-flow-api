package com.financeflow.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.main.banner-mode=off"
})
class TransactionLimitsRegressionTest {
    private static final String TOKEN = TokenCodec.generate();
    private static final String DATABASE = "jdbc:h2:mem:limits_" + UUID.randomUUID();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> DATABASE);
        properties.add("app.bootstrap.admin-token", () -> TOKEN);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @ParameterizedTest
    @ExtendWith(OutputCaptureExtension.class)
    @CsvSource({
            "256, 1, 10.00",
            "1, 256, 10.00",
            "1, 1, 10000000000000.00",
            "1, 1, 9999999999999.995"
    })
    void rejectColumnOverflowBeforeSaving(int descriptionLength, int categoryLength,
                                          String value, CapturedOutput output) throws Exception {
        long before = count();
        int status = submit(descriptionLength, categoryLength, value, "EMAIL");
        assertThat(count()).isEqualTo(before);
        assertThat(status).isEqualTo(400);
        assertThat(output.getAll()).doesNotContain("D".repeat(16), "C".repeat(16),
                "10000000000000.00", "9999999999999.995", "[EMAIL]");
    }

    @Test
    void allowExactColumnLimits() throws Exception {
        long before = count();
        assertThat(submit(255, 255, "9999999999999.99", "EMAIL")).isEqualTo(201);
        assertThat(count()).isEqualTo(before + 1);
    }

    @Test
    void invalidChannelMustNotSave() throws Exception {
        long before = count();
        assertThat(submit(10, 10, "150.90", "UNKNOWN")).isEqualTo(400);
        assertThat(count()).isEqualTo(before);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void invalidValueDoesNotAppearInTheLogs(CapturedOutput output) throws Exception {
        long before = count();
        assertThat(submit(10, 10, "\"invalid-test-amount\"", "EMAIL")).isEqualTo(400);
        assertThat(count()).isEqualTo(before);
        assertThat(output.getAll()).doesNotContain("invalid-test-amount", "[EMAIL]");
    }

    private int submit(int descriptionLength, int categoryLength, String value,
                       String channel) throws Exception {
        String body = """
                {"description":"%s","category":"%s","value":%s,"notificationType":"%s"}
                """.formatted("D".repeat(descriptionLength), "C".repeat(categoryLength), value, channel);
        return post("/transactions", body);
    }

    private int post(String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private long count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions", Long.class);
    }
}
