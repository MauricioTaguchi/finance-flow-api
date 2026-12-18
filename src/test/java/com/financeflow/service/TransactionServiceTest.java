package com.financeflow.service;

import com.financeflow.event.NotificationOutbox;
import com.financeflow.factory.NotificationFactory;
import com.financeflow.repository.TransactionRepository;
import com.financeflow.security.AuthenticatedPrincipal;
import com.financeflow.security.CurrentPrincipal;
import com.financeflow.security.PrincipalRole;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class TransactionServiceTest {
    @Test void unknownChannelRejectedBeforeAnyLedgerOrEventInteraction() {
        var repository = mock(TransactionRepository.class);
        var publisher = mock(ApplicationEventPublisher.class);
        var current = mock(CurrentPrincipal.class);
        when(current.require()).thenReturn(
                new AuthenticatedPrincipal(UUID.randomUUID(), "test", PrincipalRole.USER, "unused"));
        var outbox = mock(NotificationOutbox.class);
        var service = new TransactionService(repository, publisher, current, new NotificationFactory(List.of()),
                outbox, mock(PlatformTransactionManager.class));
        assertThatThrownBy(() -> service.create("Example", BigDecimal.ONE, "TEST", "INVALID", "retry"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Tipo de notificação inválido.");
        verifyNoInteractions(repository, publisher, outbox);
    }
}
