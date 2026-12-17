package com.financeflow.entity;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransactionTest {

    @Test
    void rejectsAnAmountThatRoundsToZero() {
        assertThatThrownBy(() -> new Transaction("Mercado", new BigDecimal("0.004"), "TEST", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizesFinancialData() {
        Transaction transaction = new Transaction(" Mercado ", new BigDecimal("10.129"), " alimentação ", null);

        assertThat(transaction.getDescription()).isEqualTo("Mercado");
        assertThat(transaction.getValue()).isEqualByComparingTo("10.13");
        assertThat(transaction.getCategory()).isEqualTo("ALIMENTAÇÃO");
        assertThat(transaction.getCreatedAt()).isNotNull();
    }

    @Test
    void creationTimeUsesTheSamePrecisionAsTheStoredTimestamp() {
        LocalDateTime timestamp = LocalDateTime.parse("2026-01-15T09:59:59.999999999");
        Transaction transaction = new Transaction("Mercado", BigDecimal.TEN, "TEST", timestamp);
        assertThat(transaction.getCreatedAt()).isEqualTo(timestamp.withNano(999999000));
    }

    @Test
    void enforcesDomainInvariants() {
        assertThatThrownBy(() -> new Transaction("", BigDecimal.TEN, "X", null))
                .hasMessageContaining("descrição");
        assertThatThrownBy(() -> new Transaction("X", BigDecimal.ZERO, "X", null))
                .hasMessageContaining("maior que zero");
        assertThatThrownBy(() -> new Transaction("X", BigDecimal.TEN, "", null))
                .hasMessageContaining("categoria");
    }
}
