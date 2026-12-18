package com.financeflow.event;

import com.financeflow.factory.NotificationFactory;
import com.financeflow.repository.TransactionRepository;
import com.financeflow.security.AuthenticatedPrincipal;
import com.financeflow.security.CurrentPrincipal;
import com.financeflow.security.PrincipalRole;
import com.financeflow.security.TokenCodec;
import com.financeflow.service.TransactionService;
import com.financeflow.strategy.EmailNotificationStrategy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "app.outbox.poll-delay=PT1H")
class NotificationOutboxTest {
    private static final String TOKEN = TokenCodec.generate();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:h2:mem:outbox");
        properties.add("app.bootstrap.admin-token", () -> TOKEN);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired NotificationOutbox outbox;
    @Autowired TransactionService service;
    @Autowired PlatformTransactionManager manager;
    @Autowired TransactionRepository repository;
    @Autowired CurrentPrincipal current;
    @Autowired NotificationFactory channels;
    @Autowired MeterRegistry metrics;
    @MockitoBean EmailNotificationStrategy email;
    private TransactionService withoutSignal;

    @BeforeEach
    void setup() {
        UUID owner = jdbc.queryForObject("SELECT id FROM auth_principals WHERE role = 'ADMIN'", UUID.class);
        var actor = new AuthenticatedPrincipal(owner, "test", PrincipalRole.ADMIN, TokenCodec.hash(TOKEN));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor, null, List.of()));
        when(email.getType()).thenReturn("EMAIL");
        // Simulate a process stopping after commit and before the in-memory signal is handled.
        withoutSignal = new TransactionService(repository, ignored -> {}, current, channels, outbox, manager);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    private TransactionService.Registration buy(TransactionService writer, String key) {
        return writer.create("Private purchase", BigDecimal.TEN, "PRIVATE", "EMAIL", key);
    }

    private int pending() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notification_outbox", Integer.class);
    }

    private int purchases() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions", Integer.class);
    }

    @Test void aFailedEnqueueRollsBackThePurchaseAndItsRetryKey() {
        int before = purchases();
        // Force a factory/schema mismatch so the failure occurs after the purchase insert.
        when(email.getType()).thenReturn("OTHER");
        assertThatThrownBy(() -> service.create("Private purchase", BigDecimal.TEN, "PRIVATE", "OTHER", "failed"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(purchases()).isEqualTo(before);
        assertThat(pending()).isZero();
        verify(email, never()).send();
        when(email.getType()).thenReturn("EMAIL");
        assertThat(buy(service, "failed").replayed()).isFalse();
        verify(email).send();
    }

    @Test void anOuterRollbackDiscardsThePurchaseAndThePendingNotification() {
        int before = purchases();
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            buy(service, "rolled-back");
            assertThat(pending()).isOne();
            verify(email, never()).send();
            status.setRollbackOnly();
        });
        outbox.drain();
        assertThat(purchases()).isEqualTo(before);
        assertThat(pending()).isZero();
        verify(email, never()).send();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failureDefersTheSameRowAndReplayDoesNotBypassBackoff(CapturedOutput output) {
        double retries = metrics.counter("financeflow.outbox.deferred").count();
        double sent = metrics.counter("financeflow.outbox.delivered").count();
        doThrow(new IllegalStateException("sensitive detail")).doThrow(new IllegalStateException())
                .doThrow(new IllegalStateException()).doNothing().when(email).send();
        int before = purchases();
        var saved = buy(service, "retry");
        assertThat(saved.replayed()).isFalse();
        assertThat(purchases()).isEqualTo(before + 1);
        assertThat(metrics.get("financeflow.outbox.pending").gauge().value()).isOne();
        assertDelay(1, 30);
        assertThat(buy(service, "retry").replayed()).isTrue();
        outbox.drain();
        verify(email).send();
        assertThat(jdbc.queryForMap("SELECT * FROM notification_outbox").toString())
                .doesNotContain(TOKEN, "retry", "Private purchase", "PRIVATE", "sensitive detail");

        jdbc.update("UPDATE notification_outbox SET next_attempt_at = CURRENT_TIMESTAMP");
        outbox.drain();
        assertDelay(2, 60);
        jdbc.update("UPDATE notification_outbox SET attempts = 9, next_attempt_at = CURRENT_TIMESTAMP");
        outbox.drain();
        assertDelay(10, 3600);
        jdbc.update("UPDATE notification_outbox SET next_attempt_at = CURRENT_TIMESTAMP");
        outbox.drain();
        outbox.deliver(saved.transaction().getId());
        assertThat(buy(service, "retry").replayed()).isTrue();
        verify(email, times(4)).send();
        assertThat(pending()).isZero();
        assertThat(purchases()).isEqualTo(before + 1);
        assertThat(metrics.counter("financeflow.outbox.deferred").count()).isEqualTo(retries + 3);
        assertThat(metrics.counter("financeflow.outbox.delivered").count()).isEqualTo(sent + 1);
        assertThat(output.getAll()).doesNotContain(TOKEN, "Private purchase", "sensitive detail");
    }

    private void assertDelay(long attempts, long seconds) {
        assertThat(jdbc.queryForObject("SELECT attempts FROM notification_outbox", Long.class)).isEqualTo(attempts);
        var remaining = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP, next_attempt_at FROM notification_outbox",
                (rs, i) -> Duration.between(rs.getObject(1, OffsetDateTime.class), rs.getObject(2, OffsetDateTime.class)));
        assertThat(remaining).isBetween(Duration.ofSeconds(seconds - 10), Duration.ofSeconds(seconds));
    }

    @Test void aNewWorkerRecoversUnsignalledPurchasesInBoundedBatches() {
        for (int i = 0; i <= NotificationOutbox.BATCH_SIZE; i++) buy(withoutSignal, null);
        verify(email, never()).send();
        assertThat(pending()).isEqualTo(NotificationOutbox.BATCH_SIZE + 1);
        var registry = new SimpleMeterRegistry();
        try {
            var restarted = new NotificationOutbox(jdbc, channels, manager, registry);
            restarted.drain();
            assertThat(pending()).isOne();
            verify(email, times(NotificationOutbox.BATCH_SIZE)).send();
            restarted.drain();
            assertThat(pending()).isZero();
            verify(email, times(NotificationOutbox.BATCH_SIZE + 1)).send();
        } finally {
            registry.close();
        }
    }

    @Test void concurrentPollAndImmediateSignalCannotSendTheSameRowTwice() throws Exception {
        long id = buy(withoutSignal, "concurrent").transaction().getId();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(email).send();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> outbox.deliver(id));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            outbox.drain();
            verify(email).send();
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        outbox.drain();
        verify(email).send();
        assertThat(pending()).isZero();
    }
}
