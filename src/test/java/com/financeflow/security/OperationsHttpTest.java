package com.financeflow.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "app.limits.requests=6", "app.limits.seconds=300"
})
class OperationsHttpTest {
    private static final String ADMIN = TokenCodec.generate();
    private static final String DATABASE = "jdbc:h2:mem:limits_" + UUID.randomUUID();
    private static final String PRINCIPALS = "/admin/principals";
    private static final String TRANSACTIONS = "/transactions";
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(5)).build();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE);
        registry.add("app.bootstrap.admin-token", () -> ADMIN);
    }

    @LocalServerPort int port;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void onlyMinimalHealthIsPublicAndMetricsRequireAnAdministrator() throws Exception {
        var user = newUser();
        for (String probe : List.of("", "/liveness", "/readiness")) {
            var health = get("/actuator/health" + probe, null);
            assertThat(health.statusCode()).isEqualTo(200);
            var payload = json.readTree(health.body());
            if (probe.isEmpty()) {
                assertThat(payload.propertyNames()).containsExactlyInAnyOrder("status", "groups");
                assertThat(json.readValue(payload.get("groups").toString(), String[].class))
                        .containsExactlyInAnyOrder("liveness", "readiness");
            } else {
                assertThat(payload.propertyNames()).containsExactly("status");
            }
            assertThat(payload.get("status").asString()).isEqualTo("UP");
        }
        for (String path : List.of("/actuator/health/db", "/actuator/info",
                "/actuator/metrics", "/actuator/metrics/http.server.requests")) {
            assertThat(get(path, null).statusCode()).isEqualTo(401);
            assertThat(get(path, user.token()).statusCode()).isEqualTo(403);
        }
        assertThat(get("/actuator/metrics", ADMIN).statusCode()).isEqualTo(200);
    }

    @Test
    void rotationDoesNotResetTheBudgetAndRejectionsDoNotWriteOrTagAccountData() throws Exception {
        var owner = newUser();
        var other = newUser();
        for (int i = 0; i < 6; i++) {
            assertThat(get(TRANSACTIONS + "?marker=private-marker", owner.token()).statusCode()).isEqualTo(200);
        }
        var rotation = post(PRINCIPALS + "/" + owner.id() + "/rotate-token", ADMIN, "{}");
        assertThat(rotation.statusCode()).isEqualTo(200);
        String replacement = json.readTree(rotation.body()).get("token").asString();
        assertThat(get(TRANSACTIONS, owner.token()).statusCode()).isEqualTo(401);
        var blocked = post(TRANSACTIONS, replacement, """
                {"value":10,"description":"private-marker","category":"TEST","notificationType":"EMAIL"}
                """);
        assertThat(blocked.statusCode()).isEqualTo(429);
        assertThat(blocked.headers().firstValue("Cache-Control")).contains("no-store");
        long delay = Long.parseLong(blocked.headers().firstValue("Retry-After").orElseThrow());
        assertThat(delay).isBetween(1L, 300L);
        assertThat(blocked.body()).contains("Limite de requisições").doesNotContain("private-marker", replacement);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE owner_id = ?",
                Integer.class, owner.id())).isZero();
        assertThat(get(TRANSACTIONS, other.token()).statusCode()).isEqualTo(200);

        var timing = get("/actuator/metrics/http.server.requests?tag=status:429", ADMIN);
        assertThat(timing.statusCode()).isEqualTo(200);
        assertThat(timing.body()).contains("COUNT", "TOTAL_TIME").doesNotContain(owner.id().toString(), replacement);
        var route = get("/actuator/metrics/http.server.requests?tag=uri:" + TRANSACTIONS, ADMIN);
        assertThat(route.statusCode()).isEqualTo(200);
        assertThat(route.body()).contains("COUNT", "TOTAL_TIME");
        var counts = get("/actuator/metrics/api.requests.rejected?tag=limit:account", ADMIN);
        assertThat(counts.statusCode()).isEqualTo(200);
        assertThat(counts.body()).contains("COUNT").doesNotContain(owner.id().toString(), replacement);
        assertThat(get("/actuator/metrics/http.server.requests", ADMIN).body())
                .doesNotContain("private-marker", owner.id().toString(), owner.token(), replacement);
    }

    private record Account(UUID id, String token) {}

    private Account newUser() throws Exception {
        String body = """
                {"username":"test-%s","role":"USER"}
                """.formatted(UUID.randomUUID());
        var response = post(PRINCIPALS, ADMIN, body);
        assertThat(response.statusCode()).isEqualTo(201);
        var account = json.readTree(response.body());
        return new Account(UUID.fromString(account.at("/principal/id").asString()), account.get("token").asString());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        return send(path, token, null, null);
    }

    private HttpResponse<String> post(String path, String token, String body) throws Exception {
        return send(path, token, body, "application/json");
    }

    private HttpResponse<String> send(String path, String token, String body, String type) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofString(body));
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
