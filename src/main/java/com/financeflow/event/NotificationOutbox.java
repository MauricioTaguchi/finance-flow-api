package com.financeflow.event;

import com.financeflow.factory.NotificationFactory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;

@Component
public class NotificationOutbox {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationOutbox.class);
    static final int BATCH_SIZE = 25;
    private static final String DUE = """
            SELECT transaction_id, channel, attempts, CURRENT_TIMESTAMP AS db_now
            FROM notification_outbox WHERE next_attempt_at <= CURRENT_TIMESTAMP
            """;
    private static final String NEXT = DUE + """
            ORDER BY next_attempt_at, transaction_id FETCH FIRST 1 ROW ONLY FOR UPDATE SKIP LOCKED
            """;
    private static final String BY_ID = DUE + " AND transaction_id = ? FOR UPDATE SKIP LOCKED";

    private final JdbcTemplate jdbc;
    private final NotificationFactory channels;
    private final TransactionTemplate attempt;
    private final Counter delivered;
    private final Counter deferred;
    private final Counter failures;

    public NotificationOutbox(JdbcTemplate jdbc, NotificationFactory channels,
                              PlatformTransactionManager manager, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.channels = channels;
        attempt = new TransactionTemplate(manager);
        attempt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        delivered = metrics.counter("financeflow.outbox.delivered");
        deferred = metrics.counter("financeflow.outbox.deferred");
        failures = metrics.counter("financeflow.outbox.errors");
        metrics.gauge("financeflow.outbox.pending", jdbc,
                db -> db.queryForObject("SELECT COUNT(*) FROM notification_outbox", Long.class));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(long transactionId, String channel) {
        jdbc.update("INSERT INTO notification_outbox (transaction_id, channel) VALUES (?, ?)",
                transactionId, channel);
    }

    void deliver(long transactionId) {
        process(BY_ID, transactionId);
    }

    void drain() {
        for (int i = 0; i < BATCH_SIZE; i++) {
            if (!process(NEXT)) break;
        }
    }

    private enum Result { EMPTY, SENT, RETRY }

    private boolean process(String sql, Object... params) {
        try {
            Result result = attempt.execute(status -> {
                var rows = jdbc.query(sql, (rs, row) -> new Pending(rs.getLong("transaction_id"),
                        rs.getString("channel"), rs.getLong("attempts"),
                        rs.getObject("db_now", OffsetDateTime.class)), params);
                return rows.isEmpty() ? Result.EMPTY : dispatch(rows.get(0));
            });
            if (result == Result.SENT) delivered.increment();
            if (result == Result.RETRY) deferred.increment();
            return result != Result.EMPTY;
        } catch (RuntimeException failure) {
            // The purchase is committed. A failed delivery transaction leaves the row pending.
            failures.increment();
            LOG.warn("Falha ao processar a fila de avisos. A próxima rodada retomará as pendências.");
            return false;
        }
    }

    private record Pending(long transactionId, String channel, long attempts, OffsetDateTime now) {}

    // These strategies only write a fixed local log message. Never hold this lock over a network call.
    private Result dispatch(Pending row) {
        try {
            channels.getStrategy(row.channel()).send();
        } catch (RuntimeException failure) {
            long delaySeconds = Math.min(3600L, 30L << Math.min(row.attempts(), 7L));
            jdbc.update("""
                    UPDATE notification_outbox SET attempts = attempts + 1, next_attempt_at = ?
                    WHERE transaction_id = ?
                    """, row.now().plusSeconds(delaySeconds), row.transactionId());
            return Result.RETRY;
        }
        jdbc.update("DELETE FROM notification_outbox WHERE transaction_id = ?", row.transactionId());
        return Result.SENT;
    }
}
