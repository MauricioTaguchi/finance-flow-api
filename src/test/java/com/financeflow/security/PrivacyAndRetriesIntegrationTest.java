package com.financeflow.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "app.retention.review-after-days=30")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class PrivacyAndRetriesIntegrationTest {
    static final String ADMIN = "Bearer " + TokenCodec.generate();
    static final String REQUEST = "/me/erasure-requests";
    static final String QUEUE = "/admin/erasure-requests";
    static final String CONFIRM = "{\"confirm\":true}";
    static String ready(long version) {
        return "{\"decision\":\"READY_FOR_MANUAL_ERASURE\",\"version\":" + version + "}";
    }

    static String defer(long version, LocalDate date) {
        return "{\"decision\":\"DEFERRED\",\"reviewOn\":\"" + date + "\",\"version\":" + version + "}";
    }

    static final String PURCHASE = """
        {"description":"Private entry","category":"market","value":10.125,"notificationType":"EMAIL"}
        """;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry settings) {
        settings.add("app.bootstrap.admin-token", () -> ADMIN.substring(7));
        settings.add("spring.datasource.url", () -> "jdbc:h2:mem:privacy-test");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    record Account(UUID id, String auth) {}

    Account account(String role) throws Exception {
        var body = json.writeValueAsString(Map.of("username", "test-" + UUID.randomUUID(), "role", role));
        JsonNode response = read(send(ADMIN, "/admin/principals", body).andExpect(status().isCreated()));
        return new Account(UUID.fromString(response.at("/principal/id").asText()), "Bearer " + response.get("token").asText());
    }

    ResultActions send(String auth, String path, String body) throws Exception {
        return mvc.perform(post(path).header("Authorization", auth).contentType("application/json").content(body));
    }

    ResultActions purchase(Account owner, String key, String body) throws Exception {
        return mvc.perform(post("/transactions").header("Authorization", owner.auth)
                .header("Idempotency-Key", key).contentType("application/json").content(body));
    }

    JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    @Test void authenticationAndRoleBoundaries() throws Exception {
        for (String path : List.of("/me/export", REQUEST, QUEUE, "/admin/retention-review")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
        mvc.perform(post(REQUEST).contentType("application/json").content(CONFIRM)).andExpect(status().isUnauthorized());
        Account user = account("USER");
        mvc.perform(get(QUEUE).header("Authorization", user.auth)).andExpect(status().isForbidden());
        mvc.perform(get("/admin/retention-review").header("Authorization", user.auth)).andExpect(status().isForbidden());
        send(user.auth, QUEUE + "/" + UUID.randomUUID() + "/review", ready(0)).andExpect(status().isForbidden());
        send(ADMIN, "/admin/principals/" + user.id + "/revoke", "").andExpect(status().isNoContent());
        mvc.perform(get("/me/export").header("Authorization", user.auth)).andExpect(status().isUnauthorized());
        send(user.auth, REQUEST, CONFIRM).andExpect(status().isUnauthorized());
    }

    @Test void exportsArePrivateAndNeverReturnSecretsOrQuarantinedRows() throws Exception {
        Account owner = account("USER");
        Account other = account("USER");
        var key = UUID.randomUUID().toString();
        purchase(owner, key, PURCHASE).andExpect(status().isCreated());
        purchase(other, key, PURCHASE.replace("Private entry", "Other account")).andExpect(status().isCreated());
        jdbc.update("""
            INSERT INTO transactions(description,category,transaction_value,created_at)
            VALUES ('Quarantine','PRIVATE',4,CURRENT_TIMESTAMP)
            """);
        send(owner.auth, REQUEST, CONFIRM).andExpect(status().isAccepted());
        var data = read(mvc.perform(get("/me/export").param("ownerId", other.id.toString())
                        .header("Authorization", owner.auth))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.account.id").value(owner.id.toString()))
                .andExpect(jsonPath("$.transactions.length()").value(1))
                .andExpect(jsonPath("$.transactions[0].description").value("Private entry"))
                .andExpect(jsonPath("$.transactions[0].notificationType").value("EMAIL"))
                .andExpect(jsonPath("$.erasureRequests.length()").value(1)));
        assertThat(data.toString()).doesNotContain("Other account", "Quarantine", other.id.toString(),
                key, owner.auth.substring(7), TokenCodec.hash(owner.auth.substring(7)), "token", "Hash", "ownerId");
        for (String auth : List.of(other.auth, ADMIN)) {
            var foreign = read(mvc.perform(get("/me/export").header("Authorization", auth)).andExpect(status().isOk()));
            assertThat(foreign.toString()).doesNotContain(owner.id.toString(), "Private entry", "Quarantine");
            assertThat(foreign.get("erasureRequests")).isEmpty();
        }
    }

    @Test void explicitConfirmationAndSeparateReviewerRequired() throws Exception {
        var owner = account("ADMIN");
        for (String body : List.of("{}", "{\"confirm\":false}", "{\"confirm\":\"true\"}", "{\"confirm\":1}",
                "{\"confirm\":false,\"confirm\":true}", "{\"confirm\":true,\"confirm\":false}",
                "{\"confirm\":true,\"ownerId\":\"" + owner.id + "\"}")) {
            send(owner.auth, REQUEST, body).andExpect(status().isBadRequest());
        }
        mvc.perform(get(REQUEST).header("Authorization", owner.auth)).andExpect(jsonPath("$").isEmpty());
        var receipt = read(send(owner.auth, REQUEST, CONFIRM).andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("PENDING")));
        assertThat(read(send(owner.auth, REQUEST, CONFIRM))).isEqualTo(receipt);
        String path = QUEUE + "/" + receipt.get("id").asText() + "/review";
        send(owner.auth, path, ready(0)).andExpect(status().isForbidden());
        send(ADMIN, path, "{\"decision\":\"DEFERRED\",\"version\":0}").andExpect(status().isBadRequest());
        send(ADMIN, path, defer(0, LocalDate.of(2001, 1, 1)))
                .andExpect(status().isBadRequest());
        LocalDate next = LocalDate.now(ZoneOffset.UTC).plusDays(10);
        send(ADMIN, path, defer(0, next)).andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewOn").value(next.toString()));
        send(ADMIN, path, ready(1)).andExpect(status().isOk());
        send(ADMIN, path, ready(2)).andExpect(status().isConflict());
        mvc.perform(get(REQUEST).header("Authorization", owner.auth))
                .andExpect(jsonPath("$[0].status").value("READY_FOR_MANUAL_ERASURE"))
                .andExpect(jsonPath("$[0].reviewedBy").doesNotExist());
        var queue = read(mvc.perform(get(QUEUE).header("Authorization", ADMIN)).andExpect(status().isOk()));
        assertThat(queue.toString()).contains(owner.id.toString()).doesNotContain("description", "value", "username", "token");
    }

    @Test void reviewDateRequiresAnExactIsoCalendarDateBeforeAnyDecision() throws Exception {
        var owner = account("USER");
        var receipt = read(send(owner.auth, REQUEST, CONFIRM));
        var id = UUID.fromString(receipt.get("id").asText());
        String path = QUEUE + "/" + id + "/review";
        for (String invalid : List.of("20270101", "30000", "[2099,12,31]", "\"2099-12-31T00:00:00Z\"",
                "\"2099-02-29\"", "\"2099-1-2\"", "\" 2099-12-31 \"", "null", "true")) {
            send(ADMIN, path, "{\"decision\":\"DEFERRED\",\"version\":0,\"reviewOn\":" + invalid + "}")
                    .andExpect(status().isBadRequest());
        }
        assertThat(read(send(owner.auth, REQUEST, CONFIRM))).isEqualTo(receipt);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM erasure_review_history WHERE request_id = ?",
                Integer.class, id)).isZero();
        var future = LocalDate.now(ZoneOffset.UTC).plusDays(7);
        send(ADMIN, path, defer(0, future)).andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewOn").value(future.toString()))
                .andExpect(jsonPath("$.version").value(1));
    }

    @Test void reviewVersionRequiresANonNegativeJsonInteger() throws Exception {
        var owner = account("USER");
        var receipt = read(send(owner.auth, REQUEST, CONFIRM).andExpect(jsonPath("$.version").value(0)));
        String path = QUEUE + "/" + receipt.get("id").asText() + "/review";
        send(ADMIN, path, "{\"decision\":\"READY_FOR_MANUAL_ERASURE\"}").andExpect(status().isBadRequest());
        for (String invalid : List.of("null", "-1", "\"0\"", "0.0", "0e0", "true", "[]", "{}", "9223372036854775808")) {
            send(ADMIN, path, "{\"decision\":\"READY_FOR_MANUAL_ERASURE\",\"version\":" + invalid + "}")
                    .andExpect(status().isBadRequest());
        }
        assertThat(read(send(owner.auth, REQUEST, CONFIRM))).isEqualTo(receipt);
    }

    JsonNode queuedRequest(Account reviewer, UUID requestId) throws Exception {
        var queue = read(mvc.perform(get(QUEUE).header("Authorization", reviewer.auth)).andExpect(status().isOk()));
        for (var item : queue) {
            if (requestId.toString().equals(item.at("/request/id").asText())) return item.get("request");
        }
        throw new AssertionError("Request missing from the queue");
    }

    @Test void staleReviewCannotReplaceAnotherReviewersDeferral() throws Exception {
        var owner = account("USER");
        var first = account("ADMIN");
        var second = account("ADMIN");
        UUID id = UUID.fromString(read(send(owner.auth, REQUEST, CONFIRM)).get("id").asText());
        String path = QUEUE + "/" + id + "/review";
        long initial = queuedRequest(first, id).get("version").longValue();
        assertThat(queuedRequest(second, id).get("version").longValue()).isEqualTo(initial);
        LocalDate date = LocalDate.now(ZoneOffset.UTC).plusDays(7);
        send(first.auth, path, defer(initial, date)).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        send(second.auth, path, ready(initial)).andExpect(status().isConflict());
        var updated = queuedRequest(second, id);
        assertThat(updated.get("reviewOn").asText()).isEqualTo(date.toString());

        long seen = updated.get("version").longValue();
        send(second.auth, path, defer(seen, date.plusDays(1))).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));
        send(first.auth, path, defer(seen, date.plusDays(2))).andExpect(status().isConflict());
        send(first.auth, path, ready(seen)).andExpect(status().isConflict());
        mvc.perform(get(REQUEST).header("Authorization", owner.auth))
                .andExpect(jsonPath("$[0].reviewOn").value(date.plusDays(1).toString()))
                .andExpect(jsonPath("$[0].version").value(2));
        send(first.auth, path, ready(2)).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));

        assertThat(jdbc.queryForList("""
                SELECT reviewed_by FROM erasure_review_history WHERE request_id = ? ORDER BY review_version
                """, UUID.class, id)).containsExactly(first.id, second.id, first.id);
        assertThat(jdbc.queryForList("""
                SELECT review_on FROM erasure_review_history WHERE request_id = ? ORDER BY review_version
                """, LocalDate.class, id)).containsExactly(date, date.plusDays(1), null);
        var export = read(mvc.perform(get("/me/export").header("Authorization", owner.auth))
                .andExpect(jsonPath("$.erasureRequests[0].version").value(3)));
        assertThat(export.toString()).doesNotContain(first.id.toString(), second.id.toString(), "reviewedBy");
    }

    @Test void concurrentReviewsOfOneVersionAppendOnlyTheWinningDecision() throws Exception {
        var owner = account("USER");
        var reviewers = List.of(account("ADMIN"), account("ADMIN"));
        UUID id = UUID.fromString(read(send(owner.auth, REQUEST, CONFIRM)).get("id").asText());
        String path = QUEUE + "/" + id + "/review";
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var calls = reviewers.stream().map(reviewer -> executor.submit(() -> {
                start.await();
                return send(reviewer.auth, path, defer(0, LocalDate.now(ZoneOffset.UTC).plusDays(5)))
                        .andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            assertThat(List.of(calls.get(0).get(10, TimeUnit.SECONDS), calls.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            executor.shutdownNow();
        }
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM erasure_review_history WHERE request_id = ?
                """, Integer.class, id)).isEqualTo(1);
        assertThat(queuedRequest(reviewers.get(0), id).get("version").longValue()).isEqualTo(1L);
    }

    @Test
    @ResourceLock(Resources.TIME_ZONE)
    void purchasesRetentionAndReviewDatesStayInUtcWhenJvmZoneChanges() throws Exception {
        var original = TimeZone.getDefault();
        try {
            var owner = account("USER");
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+14:00"));
            LocalDateTime start = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);
            var created = read(purchase(owner, "utc", PURCHASE).andExpect(status().isCreated()));
            LocalDateTime time = LocalDateTime.parse(created.get("createdAt").asText());
            assertThat(time).isBetween(start, LocalDateTime.now(ZoneOffset.UTC));
            var id = read(send(owner.auth, REQUEST, CONFIRM)).get("id").asText();
            String path = QUEUE + "/" + id + "/review";
            send(ADMIN, path, defer(0, LocalDate.now(ZoneOffset.UTC).plusDays(1))).andExpect(status().isOk());

            TimeZone.setDefault(TimeZone.getTimeZone("GMT-12:00"));
            var exported = read(mvc.perform(get("/me/export").header("Authorization", owner.auth))
                    .andExpect(status().isOk()));
            assertThat(exported.at("/transactions/0/createdAt")).isEqualTo(created.get("createdAt"));
            assertThat(jdbc.queryForObject("SELECT created_at FROM transactions WHERE owner_id = ?",
                    LocalDateTime.class, owner.id)).isEqualTo(time);
            var cutoff = read(mvc.perform(get("/admin/retention-review").header("Authorization", ADMIN))
                    .andExpect(status().isOk())).get("before").asText();
            assertThat(LocalDateTime.parse(cutoff)).isBetween(start.minusDays(30), LocalDateTime.now(ZoneOffset.UTC).minusDays(30));
            send(ADMIN, path, defer(1, LocalDate.now(ZoneOffset.UTC))).andExpect(status().isBadRequest());
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void invalidLabelsNeitherReserveTheKeyNorNotifyAndLegacyEntriesRemainReadable(CapturedOutput output)
            throws Exception {
        var owner = account("USER");
        for (String invalid : List.of("\0", "A\0B", "\u00a0", "\u200b")) {
            String encoded = json.writeValueAsString(invalid);
            purchase(owner, "labels", PURCHASE.replace("\"Private entry\"", encoded))
                    .andExpect(status().isBadRequest());
            purchase(owner, "labels", PURCHASE.replace("\"market\"", encoded))
                    .andExpect(status().isBadRequest());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE owner_id = ?", Integer.class, owner.id))
                .isZero();
        assertThat(output.getAll()).doesNotContain("[EMAIL]");
        jdbc.update("""
                INSERT INTO transactions(owner_id, description, category, transaction_value, created_at)
                VALUES (?, '', '', 1, CURRENT_TIMESTAMP)
                """, owner.id);
        mvc.perform(get("/me/export").header("Authorization", owner.auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.transactions[0].description").value(""))
                .andExpect(jsonPath("$.transactions[0].category").value(""));
        purchase(owner, "labels", PURCHASE).andExpect(status().isCreated());
        assertThat(output.getAll()).containsOnlyOnce("[EMAIL]");
    }

    @Test void reviewThresholdDoesNotDeleteEvenAfterAuthorization() throws Exception {
        Account owner = account("USER");
        purchase(owner, "retention", PURCHASE).andExpect(status().isCreated());
        jdbc.update("UPDATE transactions SET created_at = TIMESTAMP '2000-01-01 12:00:00' WHERE owner_id = ?", owner.id);
        jdbc.update("""
                INSERT INTO transactions(description,category,transaction_value,created_at)
                VALUES ('Old legacy','OLD',10,TIMESTAMP '2000-01-01 12:00:00')
                """);
        JsonNode receipt = read(send(owner.auth, REQUEST, CONFIRM));
        send(ADMIN, QUEUE + "/" + receipt.get("id").asText() + "/review", ready(0)).andExpect(status().isOk());
        mvc.perform(get("/admin/retention-review").header("Authorization", ADMIN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.transactions").value(2)).andExpect(jsonPath("$.unassigned").value(1));
        mvc.perform(get("/me/export").header("Authorization", owner.auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.transactions.length()").value(1));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void sameKeyIsScopedToStableOwnerAndCanonicalPurchase(CapturedOutput output) throws Exception {
        var a = account("USER");
        var b = account("USER");
        String key = UUID.randomUUID().toString();
        purchase(a, key, PURCHASE.replace("EMAIL", "FAX")).andExpect(status().isBadRequest());
        purchase(a, "bad key", PURCHASE).andExpect(status().isBadRequest());
        purchase(a, "x".repeat(129), PURCHASE).andExpect(status().isBadRequest());
        var original = read(purchase(a, key, PURCHASE).andExpect(status().isCreated()));
        assertThat(original.toString()).doesNotContain("retry", "ownerId", key);
        var rotated = read(send(ADMIN, "/admin/principals/" + a.id + "/rotate-token", ""));
        var refreshed = new Account(a.id, "Bearer " + rotated.get("token").asText());
        String normalized = PURCHASE.replace("10.125", "10.13").replace("market", "MARKET").replace("EMAIL", "email");
        assertThat(read(purchase(refreshed, key, normalized).andExpect(status().isOk()))).isEqualTo(original);
        purchase(refreshed, key, PURCHASE.replace("EMAIL", "PUSH")).andExpect(status().isConflict());
        purchase(refreshed, key, PURCHASE.replace("10.125", "11")).andExpect(status().isConflict());
        purchase(b, key, PURCHASE).andExpect(status().isCreated());
        assertThat(output.getAll().split("\\[EMAIL]", -1)).hasSize(3);
        assertThat(output.getAll()).doesNotContain(key, "Private entry", "[PUSH]");
        assertThat(jdbc.queryForObject("SELECT retry_key_hash FROM transactions WHERE owner_id = ?", String.class, a.id))
                .matches("[a-f0-9]{64}").doesNotContain(key);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void rollbackLeavesTheRetryKeyAvailableWithoutNotification(CapturedOutput output) throws Exception {
        var owner = account("USER");
        var key = UUID.randomUUID().toString();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            try {
                purchase(owner, key, PURCHASE).andExpect(status().isCreated());
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            status.setRollbackOnly();
        });
        assertThat(output.getAll()).doesNotContain("[EMAIL]");
        purchase(owner, key, PURCHASE).andExpect(status().isCreated());
        assertThat(output.getAll()).containsOnlyOnce("[EMAIL]");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void concurrentRetriesNotifyAndStoreOnlyOnce(CapturedOutput output) throws Exception {
        Account owner = account("USER");
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var tasks = java.util.stream.IntStream.range(0, 2).mapToObj(i -> executor.submit(() -> {
                start.await();
                return purchase(owner, "same-key", PURCHASE).andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            assertThat(List.of(tasks.get(0).get(10, TimeUnit.SECONDS), tasks.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 201);
        } finally {
            executor.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE owner_id = ?", Integer.class, owner.id))
                .isEqualTo(1);
        assertThat(output.getAll().split("\\[EMAIL]", -1)).hasSize(2);
    }
}
