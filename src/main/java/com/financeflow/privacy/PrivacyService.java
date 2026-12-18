package com.financeflow.privacy;

import com.financeflow.security.CurrentPrincipal;
import com.financeflow.security.PrincipalAdministration.PrincipalView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class PrivacyService {
    private static final int BATCH_SIZE = 256;
    private final CurrentPrincipal current;
    private final ObjectWriter writer;
    private final JdbcTemplate jdbc;
    private final Integer reviewAfterDays;

    public PrivacyService(CurrentPrincipal current, ObjectMapper json, JdbcTemplate jdbc,
                          @Value("${app.retention.review-after-days:}") Integer reviewAfterDays) {
        this.current = current;
        // A cancelled export must never look like a complete, shorter document.
        this.writer = json.writer().without(SerializationFeature.FLUSH_AFTER_WRITE_VALUE)
                .without(StreamWriteFeature.AUTO_CLOSE_CONTENT)
                .without(StreamWriteFeature.AUTO_CLOSE_TARGET);
        this.jdbc = jdbc;
        if (reviewAfterDays != null && reviewAfterDays < 1) {
            throw new IllegalArgumentException("O intervalo para revisão deve ser positivo.");
        }
        this.reviewAfterDays = reviewAfterDays;
    }

    public record Entry(long id, String description, BigDecimal value, String category,
                        LocalDateTime createdAt, String notificationType) {}

    public record Receipt(UUID id, Instant requestedAt, String status, Instant reviewedAt, LocalDate reviewOn,
                          long version) {}
    public record ReviewItem(UUID ownerId, Receipt request) {}
    public record ReviewEvent(long version, Decision status, Instant reviewedAt, LocalDate reviewOn) {}
    public enum Status { PENDING, DEFERRED, READY_FOR_MANUAL_ERASURE }
    public record Page(int page, int size) {
        public Page {
            if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Informe página não negativa e tamanho de 1 a 100.");
            }
        }
        int offset() { return page * size; }
    }
    public record Result<T>(List<T> items, boolean hasMore) {
        static <T> Result<T> from(List<T> rows, Page page) {
            return rows.size() > page.size() ? new Result<>(rows.subList(0, page.size()), true)
                    : new Result<>(rows, false);
        }
    }
    public record RetentionReview(boolean configured, LocalDateTime before, Long transactions, Long unassigned) {}
    public enum Decision { DEFERRED, READY_FOR_MANUAL_ERASURE }

    @FunctionalInterface
    public interface ExportTarget {
        OutputStream open() throws IOException;
    }

    // Take the H2 snapshot before opening the response. Never request a principal
    // write lock or retain managed entities while the client receives the file.
    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE, rollbackFor = IOException.class)
    public void export(ExportTarget target) throws IOException {
        var account = activeAccount();
        checkInterrupted();
        try (var out = writer.createGenerator(target.open())) {
            out.writeStartObject();
            out.writeName("account");
            writer.writeValue(out, account);
            out.writeName("transactions");
            out.writeStartArray();
            long upperBound = Long.MAX_VALUE;
            while (true) {
                checkInterrupted();
                var entries = jdbc.query("""
                        SELECT id, description, transaction_value, category, created_at, retry_channel
                        FROM transactions WHERE owner_id = ? AND id <= ?
                        ORDER BY owner_id, id DESC FETCH FIRST ? ROWS ONLY
                        """, (rs, row) -> new Entry(rs.getLong("id"), rs.getString("description"),
                        rs.getBigDecimal("transaction_value"), rs.getString("category"),
                        rs.getObject("created_at", LocalDateTime.class), rs.getString("retry_channel")),
                        account.id(), upperBound, BATCH_SIZE);
                for (var entry : entries) {
                    checkInterrupted();
                    writer.writeValue(out, entry);
                }
                if (entries.size() < BATCH_SIZE) break;
                long last = entries.get(entries.size() - 1).id();
                if (last == Long.MIN_VALUE) break;
                upperBound = last - 1;
                out.flush();
            }
            checkInterrupted();
            out.writeEndArray();
            out.writeName("erasureRequests");
            writer.writeValue(out, receipts(account.id()));
            checkInterrupted();
            out.writeEndObject();
        } catch (JacksonIOException failure) {
            throw failure.getCause();
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    private PrincipalView activeAccount() {
        var identity = current.require();
        return jdbc.query("""
                SELECT id, username, created_at FROM auth_principals
                WHERE id = ? AND active = TRUE AND role = ? AND token_hash = ?
                """, (rs, row) -> new PrincipalView(rs.getObject("id", UUID.class), rs.getString("username"),
                identity.role(), true, rs.getObject("created_at", OffsetDateTime.class).toInstant()),
                identity.id(), identity.role().name(), identity.tokenHash()).stream().findFirst()
                .orElseThrow(() -> new AccessDeniedException("Access denied."));
    }

    @Transactional(readOnly = true)
    public List<Receipt> requests() {
        return receipts(activeAccount().id());
    }

    private List<Receipt> receipts(UUID owner) {
        return jdbc.query("""
                SELECT id, requested_at, status, reviewed_at, review_on, review_version
                FROM erasure_requests WHERE owner_id = ?
                """, (rs, row) -> receipt(rs), owner);
    }

    private static Receipt receipt(ResultSet rs) throws SQLException {
        OffsetDateTime reviewed = rs.getObject("reviewed_at", OffsetDateTime.class);
        return new Receipt(rs.getObject("id", UUID.class),
                rs.getObject("requested_at", OffsetDateTime.class).toInstant(), rs.getString("status"),
                reviewed == null ? null : reviewed.toInstant(), rs.getObject("review_on", LocalDate.class),
                rs.getLong("review_version"));
    }

    @Transactional
    public Receipt requestErasure() {
        UUID owner = current.lockActive().getId();
        var existing = receipts(owner);
        if (!existing.isEmpty()) return existing.get(0);
        jdbc.update("""
                INSERT INTO erasure_requests (id, owner_id, requested_at, status)
                VALUES (?, ?, CURRENT_TIMESTAMP, 'PENDING')
                """, UUID.randomUUID(), owner);
        return receipts(owner).get(0);
    }

    @Transactional(readOnly = true)
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ReviewItem> queue(Status status, boolean due, Page page) {
        activeAccount();
        String sql = """
                SELECT owner_id, id, requested_at, status, reviewed_at, review_on, review_version
                FROM erasure_requests WHERE TRUE
                """;
        var args = new ArrayList<>();
        if (status != null) {
            sql += " AND status = ?";
            args.add(status.name());
        }
        if (due) {
            sql += " AND (status = 'PENDING' OR (status = 'DEFERRED' AND review_on <= ?))";
            args.add(LocalDate.now(ZoneOffset.UTC));
        }
        sql += " ORDER BY review_on NULLS FIRST, requested_at, id";
        if (page != null) {
            sql += " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";
            args.add(page.offset());
            args.add(page.size() + 1);
        }
        var rows = jdbc.query(sql, (rs, row) -> new ReviewItem(rs.getObject("owner_id", UUID.class),
                receipt(rs)), args.toArray());
        return page == null ? new Result<>(rows, false) : Result.from(rows, page);
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Result<ReviewEvent> ownHistory(UUID id, Page page) {
        return history(id, activeAccount().id(), page);
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ReviewEvent> adminHistory(UUID id, Page page) {
        activeAccount();
        return history(id, null, page);
    }

    private Result<ReviewEvent> history(UUID id, UUID owner, Page page) {
        // Distinguish a pending case (empty history) from an absent or inaccessible one.
        var owners = jdbc.queryForList("SELECT owner_id FROM erasure_requests WHERE id = ?", UUID.class, id);
        if (owners.isEmpty() || (owner != null && !owner.equals(owners.get(0)))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var events = jdbc.query("""
                SELECT review_version, status, reviewed_at, review_on
                FROM erasure_review_history WHERE request_id = ?
                ORDER BY review_version OFFSET ? ROWS FETCH NEXT ? ROWS ONLY
                """, (rs, row) -> new ReviewEvent(rs.getLong("review_version"),
                Decision.valueOf(rs.getString("status")),
                rs.getObject("reviewed_at", OffsetDateTime.class).toInstant(),
                rs.getObject("review_on", LocalDate.class)), id, page.offset(), page.size() + 1);
        return Result.from(events, page);
    }

    @Transactional
    @PreAuthorize("hasRole('ADMIN')")
    public Receipt review(UUID id, Decision decision, LocalDate reviewOn, long expectedVersion) {
        UUID reviewer = current.lockActive().getId();
        UUID owner = jdbc.query("SELECT owner_id FROM erasure_requests WHERE id = ? FOR UPDATE",
                (rs, row) -> rs.getObject(1, UUID.class), id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (reviewer.equals(owner)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);

        if (decision == Decision.DEFERRED) {
            if (reviewOn == null || !reviewOn.isAfter(LocalDate.now(ZoneOffset.UTC))) {
                throw new IllegalArgumentException("Informe uma data futura de revisão em UTC.");
            }
        } else if (reviewOn != null) {
            throw new IllegalArgumentException("A data de revisão se aplica apenas ao adiamento.");
        }

        int changed = jdbc.update("""
                UPDATE erasure_requests
                SET status = ?, reviewed_by = ?, reviewed_at = CURRENT_TIMESTAMP, review_on = ?,
                    review_version = review_version + 1
                WHERE id = ? AND review_version = ? AND status IN ('PENDING', 'DEFERRED')
                """, decision.name(), reviewer, reviewOn, id, expectedVersion);
        if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT);
        jdbc.update("""
                INSERT INTO erasure_review_history (request_id, review_version, status, reviewed_by, reviewed_at, review_on)
                SELECT id, review_version, status, reviewed_by, reviewed_at, review_on
                FROM erasure_requests WHERE id = ?
                """, id);
        return receipts(owner).get(0);
    }

    @Transactional(readOnly = true)
    @PreAuthorize("hasRole('ADMIN')")
    public RetentionReview retentionReview() {
        if (reviewAfterDays == null) return new RetentionReview(false, null, null, null);
        // Compare stored wall times without inventing an offset for legacy entries.
        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).minusDays(reviewAfterDays).truncatedTo(ChronoUnit.MICROS);
        return jdbc.queryForObject("""
                SELECT COUNT(*), COUNT(*) - COUNT(owner_id) FROM transactions WHERE created_at < ?
                """, (rs, row) -> new RetentionReview(true, before, rs.getLong(1), rs.getLong(2)), before);
    }
}
