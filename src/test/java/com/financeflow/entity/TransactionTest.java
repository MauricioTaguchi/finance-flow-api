package com.financeflow.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransactionTest {

    @ParameterizedTest
    @ValueSource(strings = {"\0", " \0 ", "A\0B", "A\nB", "\u00a0", " \u200b\u2003\u00a0 "})
    void rejectsControlCharactersAndInvisibleLabels(String text) {
        assertThatThrownBy(() -> new Transaction(text, BigDecimal.TEN, "TEST", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Transaction("Test", BigDecimal.TEN, text, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesLengthsAfterTrimmingAndUppercasing() {
        String full = "X".repeat(255);
        Transaction saved = new Transaction(" " + full, BigDecimal.TEN, full + " ", null);
        assertThat(saved.getDescription()).isEqualTo(full);
        assertThat(saved.getCategory()).isEqualTo(full);
        assertThatThrownBy(() -> new Transaction("Café", BigDecimal.TEN, "ß".repeat(128), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesTheRoundedValueAtTheLastCent() {
        Transaction saved = new Transaction("Teste", new BigDecimal("9999999999999.994"), "Teste", null);
        assertThat(saved.getValue()).isEqualByComparingTo("9999999999999.99");
        assertThatThrownBy(() -> new Transaction("Teste", new BigDecimal("9999999999999.995"), "Teste", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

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
