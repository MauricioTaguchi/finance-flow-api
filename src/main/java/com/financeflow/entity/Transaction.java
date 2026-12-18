package com.financeflow.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.UUID;

@Entity
@Table(name = "transactions")
public class Transaction {

    private static final int TEXT_LIMIT = 255;
    private static final int PRECISION = 15;
    private static final BigDecimal ONE_CENT = new BigDecimal("0.01");
    // HALF_UP rounds this first overflowing half-cent to 10^13.
    private static final BigDecimal OVERFLOW = BigDecimal.TEN.pow(PRECISION - 2)
            .subtract(new BigDecimal("0.005"));

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_id")
    private UUID ownerId;

    @JsonIgnore
    @Column(name = "retry_key_hash", length = 64, updatable = false)
    private String retryKeyHash;

    @JsonIgnore
    @Column(name = "retry_channel", length = 16, updatable = false)
    private String retryChannel;

    @Column(nullable = false, length = TEXT_LIMIT)
    private String description;

    @Column(name = "transaction_value", nullable = false, precision = PRECISION, scale = 2)
    private BigDecimal value;

    @Column(nullable = false, length = TEXT_LIMIT)
    private String category;

    // Bind LocalDateTime directly. A conversion through java.sql.Timestamp uses the JVM zone.
    @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
    @Column(nullable = false)
    private LocalDateTime createdAt;

    protected Transaction() {
    }

    public Transaction(
            String description,
            BigDecimal value,
            String category,
            LocalDateTime createdAt
    ) {
        this.description = normalizeLabel(description, "descrição");
        if (value == null || value.compareTo(ONE_CENT) < 0) {
            throw new IllegalArgumentException("O valor deve ser maior que zero e de pelo menos R$ 0,01.");
        }
        if (value.compareTo(OVERFLOW) >= 0) {
            throw new IllegalArgumentException("O valor arredondado deve ter até 13 dígitos antes dos centavos.");
        }
        this.value = value.setScale(2, RoundingMode.HALF_UP);
        this.category = normalizeLabel(category, "categoria").toUpperCase(Locale.ROOT);
        if (this.description.length() > TEXT_LIMIT || this.category.length() > TEXT_LIMIT) {
            throw new IllegalArgumentException("Descrição e categoria devem ter até 255 caracteres cada.");
        }
        // Match TIMESTAMP(6) so the creation response and later reads agree.
        this.createdAt = (createdAt == null ? LocalDateTime.now(ZoneOffset.UTC) : createdAt)
                .truncatedTo(ChronoUnit.MICROS);
    }

    private static String normalizeLabel(String text, String field) {
        // Check before trim, which would silently remove leading or trailing controls.
        if (text != null && text.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("A " + field + " não pode conter caracteres de controle.");
        }
        String normalized = text == null ? "" : text.trim();
        if (normalized.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c)
                || Character.getType(c) == Character.FORMAT)) {
            throw new IllegalArgumentException("A " + field + " é obrigatória.");
        }
        return normalized;
    }

    public Long getId() {
        return id;
    }

    public Transaction(UUID ownerId, String description, BigDecimal value, String category, LocalDateTime createdAt) {
        this(description, value, category, createdAt);
        this.ownerId = java.util.Objects.requireNonNull(ownerId, "An owner is required for a new transaction.");
    }

    @JsonIgnore
    public UUID getOwnerId() { return ownerId; }

    @JsonIgnore
    public String getRetryChannel() { return retryChannel; }

    public void rememberRetry(String hash, String channel) {
        if (id != null || retryKeyHash != null) throw new IllegalStateException("Retry already registered.");
        retryKeyHash = hash;
        retryChannel = channel;
    }

    public boolean matchesRetry(Transaction candidate, String channel) {
        return ownerId.equals(candidate.ownerId) && description.equals(candidate.description)
                && value.compareTo(candidate.value) == 0 && category.equals(candidate.category)
                && channel.equals(retryChannel);
    }

    public String getDescription() {
        return description;
    }

    public BigDecimal getValue() {
        return value;
    }

    public String getCategory() {
        return category;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
