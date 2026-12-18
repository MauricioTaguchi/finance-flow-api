package com.financeflow.security;

import com.financeflow.privacy.PrivacyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class PrivacyExportIntegrationTest {
    private static final String ADMIN = "Bearer " + TokenCodec.generate();
    private static final String OWN = "/me/erasure-requests";
    private static final String QUEUE = "/admin/erasure-requests";

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry settings) {
        settings.add("app.bootstrap.admin-token", () -> ADMIN.substring(7));
        settings.add("spring.datasource.url", () -> "jdbc:h2:mem:export-test");
    }

    @Autowired PrivacyService privacy;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired AuthPrincipalRepository accounts;

    private final String token = TokenCodec.generate();

    private UUID owner() {
        var user = accounts.save(new AuthPrincipal("user-" + UUID.randomUUID(), PrincipalRole.USER,
                TokenCodec.hash(token)));
        return user.getId();
    }

    private void authenticate(UUID id) {
        var identity = new AuthenticatedPrincipal(id, "unused", PrincipalRole.USER, TokenCodec.hash(token));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(identity, null, List.of()));
    }

    @AfterEach void clearAuthentication() { SecurityContextHolder.clearContext(); }

    private void entries(UUID owner, int count) {
        jdbc.update("""
                INSERT INTO transactions(owner_id, description, category, transaction_value, created_at)
                SELECT ?, CONCAT('entry-', x), 'TEST', 2.50, CURRENT_TIMESTAMP FROM SYSTEM_RANGE(1, ?)
                """, owner, count);
    }

    @Test void streamingUsesTheOwnerIndexAndOneSnapshotWithoutBlockingTheOwner() throws Exception {
        UUID id = owner();
        authenticate(id);
        entries(id, 1025);
        String plan = jdbc.queryForObject("""
                EXPLAIN ANALYZE SELECT id, description, transaction_value, category, created_at, retry_channel
                FROM transactions WHERE owner_id = ? AND id <= ?
                ORDER BY owner_id, id DESC FETCH FIRST ? ROWS ONLY
                """, String.class, id, Long.MAX_VALUE, 256);
        assertThat(plan).containsIgnoringCase("ix_transaction_export").contains("scanCount: 256");
        var executor = Executors.newSingleThreadExecutor();
        try {
            var output = new ByteArrayOutputStream() {
                int flushes;
                @Override public void flush() {
                    if (++flushes != 1) return;
                    try {
                        executor.submit(() -> {
                            submit("Bearer " + token, OWN, "{\"confirm\":true}").andExpect(status().isAccepted());
                            return jdbc.update("""
                                    UPDATE transactions SET description = 'later'
                                    WHERE owner_id = ? AND description = 'entry-1'
                                    """, id);
                        }).get(10, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
            };
            privacy.export(() -> output);
            assertThat(output.flushes).isGreaterThan(1);
            var data = json.readTree(output.toByteArray());
            assertThat(data.get("transactions").size()).isEqualTo(1025);
            for (int i = 0; i < 1025; i++) {
                assertThat(data.get("transactions").get(i).get("description").asText())
                        .isEqualTo("entry-" + (1025 - i));
            }
            assertThat(data.get("erasureRequests")).isEmpty();
            assertThat(privacy.requests()).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE owner_id=? AND description='later'",
                    Integer.class, id)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void aRotatedCredentialCannotOpenAnExport() {
        var id = owner();
        authenticate(id);
        jdbc.update("UPDATE auth_principals SET token_hash=? WHERE id=?", TokenCodec.hash(TokenCodec.generate()), id);
        assertThatThrownBy(() -> privacy.export(() -> { throw new AssertionError("Unexpected response"); }))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void interruptionKeepsTheSignalAndDoesNotCloseAPartialJsonDocument() {
        var id = owner();
        entries(id, 600);
        authenticate(id);
        var output = new ByteArrayOutputStream() {
            @Override public void flush() { Thread.currentThread().interrupt(); }
        };
        try {
            assertThatThrownBy(() -> privacy.export(() -> output)).isInstanceOf(InterruptedIOException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(output.size()).isPositive();
        assertThatThrownBy(() -> json.readTree(output.toByteArray())).isInstanceOf(tools.jackson.core.JacksonException.class);
        var failure = new IOException("Disconnected");
        assertThatThrownBy(() -> privacy.export(() -> new ByteArrayOutputStream() {
            @Override public void flush() throws IOException { throw failure; }
        })).isSameAs(failure);
    }

    private ResultActions submit(String auth, String path, String body) throws Exception {
        return mvc.perform(post(path).header("Authorization", auth).contentType("application/json").content(body));
    }

    private ResultActions fetch(String auth, String path) throws Exception {
        return mvc.perform(get(path).header("Authorization", auth));
    }

    private JsonNode request(String auth) throws Exception {
        var response = submit(auth, OWN, "{\"confirm\":true}").andExpect(status().isAccepted());
        return json.readTree(response.andReturn().getResponse().getContentAsByteArray());
    }

    @Test void historyIsPagedAndNeverIdentifiesTheReviewerOrAnotherOwner() throws Exception {
        UUID user = owner();
        String auth = "Bearer " + token;
        String id = request(auth).get("id").asText();
        String path = "/" + id + "/history";
        fetch(auth, OWN + path).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        fetch(ADMIN, OWN + path).andExpect(status().isNotFound());
        fetch(auth, QUEUE + path).andExpect(status().isForbidden());
        fetch(auth, OWN + "/" + UUID.randomUUID() + "/history").andExpect(status().isNotFound());
        mvc.perform(get(OWN + path)).andExpect(status().isUnauthorized());
        String review = QUEUE + "/" + id + "/review";
        LocalDate date = LocalDate.now(ZoneOffset.UTC).plusDays(2);
        submit(ADMIN, review, "{\"decision\":\"DEFERRED\",\"reviewOn\":\"" + date + "\",\"version\":0}")
                .andExpect(status().isOk());
        submit(ADMIN, review, "{\"decision\":\"READY_FOR_MANUAL_ERASURE\",\"version\":1}")
                .andExpect(status().isOk());
        for (String route : List.of(OWN, QUEUE)) {
            String credential = route.equals(OWN) ? auth : ADMIN;
            var first = fetch(credential, route + path + "?size=1").andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store")).andExpect(header().string("X-Has-More", "true"))
                    .andExpect(jsonPath("$[0].version").value(1)).andExpect(jsonPath("$[0].status").value("DEFERRED"))
                    .andExpect(jsonPath("$[0].reviewOn").value(date.toString()))
                    .andExpect(jsonPath("$[0].reviewedAt").isString()).andReturn().getResponse().getContentAsString();
            assertThat(first).doesNotContain(user.toString(), "reviewedBy", "ownerId", "username", "token");
            fetch(credential, route + path + "?size=1&page=1").andExpect(header().string("X-Has-More", "false"))
                    .andExpect(jsonPath("$[0].version").value(2))
                    .andExpect(jsonPath("$[0].status").value("READY_FOR_MANUAL_ERASURE"));
            fetch(credential, route + path + "?size=101").andExpect(status().isBadRequest());
        }
    }

    @Test void dueIncludesPendingAndMatureDeferralsOnlyAndSupportsPaging() throws Exception {
        UUID reviewer = jdbc.queryForObject("SELECT id FROM auth_principals WHERE role='ADMIN'", UUID.class);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        for (int days : List.of(-1, 0, 1)) {
            var principal = accounts.save(new AuthPrincipal("user-" + UUID.randomUUID(), PrincipalRole.USER,
                    TokenCodec.hash(TokenCodec.generate())));
            jdbc.update("""
                    INSERT INTO erasure_requests(id, owner_id, requested_at, status, review_version, reviewed_by,
                                                 reviewed_at, review_on)
                    VALUES (?, ?, CURRENT_TIMESTAMP, 'DEFERRED', 1, ?, CURRENT_TIMESTAMP, ?)
                    """, UUID.randomUUID(), principal.getId(), reviewer, today.plusDays(days));
        }
        owner();
        String id = request("Bearer " + token).get("id").asText();
        String filter = QUEUE + "?due=true&status=DEFERRED&size=1";
        fetch(ADMIN, filter).andExpect(header().string("X-Has-More", "true"))
                .andExpect(jsonPath("$[0].request.reviewOn").value(today.minusDays(1).toString()));
        fetch(ADMIN, filter + "&page=1").andExpect(header().string("X-Has-More", "false"))
                .andExpect(jsonPath("$[0].request.reviewOn").value(today.toString()));
        String due = fetch(ADMIN, QUEUE + "?due=true").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(due).contains(id).doesNotContain(today.plusDays(1).toString(), "READY_FOR_MANUAL_ERASURE");
        for (String invalid : List.of("due=yes", "status=INVALID", "page=-1", "size=0", "size=101",
                "size=1&size=2", "page=2147483647&size=2")) {
            fetch(ADMIN, QUEUE + "?" + invalid).andExpect(status().isBadRequest());
        }
    }
}
