package com.financeflow.privacy;

import com.financeflow.entity.Transaction;
import com.financeflow.repository.TransactionRepository;
import com.financeflow.security.CurrentPrincipal;
import com.financeflow.security.PrincipalAdministration.PrincipalView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class PrivacyService {
    private final CurrentPrincipal current;
    private final TransactionRepository transactions;
    private final JdbcTemplate jdbc;
    private final Integer reviewAfterDays;

    public PrivacyService(CurrentPrincipal current, TransactionRepository transactions, JdbcTemplate jdbc,
                          @Value("${app.retention.review-after-days:}") Integer reviewAfterDays) {
        this.current = current;
        this.transactions = transactions;
        this.jdbc = jdbc;
        if (reviewAfterDays != null && reviewAfterDays < 1) {
            throw new IllegalArgumentException("O intervalo para revisão deve ser positivo.");
        }
        this.reviewAfterDays = reviewAfterDays;
    }

    public record Entry(Long id, String description, BigDecimal value, String category,
                        LocalDateTime createdAt, String notificationType) {
        static Entry from(Transaction t) {
            return new Entry(t.getId(), t.getDescription(), t.getValue(), t.getCategory(),
                    t.getCreatedAt(), t.getRetryChannel());
        }
    }

    public record Receipt(UUID id, Instant requestedAt, String status, Instant reviewedAt, LocalDate reviewOn,
                          long version) {}
    public record Export(PrincipalView account, List<Entry> transactions, List<Receipt> erasureRequests) {}
    public record ReviewItem(UUID ownerId, Receipt request) {}
    public record RetentionReview(boolean configured, LocalDateTime before, Long transactions, Long unassigned) {}
    public enum Decision { DEFERRED, READY_FOR_MANUAL_ERASURE }

    @Transactional
    public Export export() {
        var owner = current.lockActive();
        var entries = transactions.findByOwnerIdOrderByIdDesc(owner.getId()).stream().map(Entry::from).toList();
        return new Export(PrincipalView.from(owner), entries, receipts(owner.getId()));
    }

    @Transactional(readOnly = true)
    public List<Receipt> requests() {
        return receipts(current.require().id());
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
    public List<ReviewItem> queue() {
        return jdbc.query("""
                SELECT owner_id, id, requested_at, status, reviewed_at, review_on, review_version
                FROM erasure_requests ORDER BY review_on NULLS FIRST, requested_at
                """, (rs, row) -> new ReviewItem(rs.getObject("owner_id", UUID.class), receipt(rs)));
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
