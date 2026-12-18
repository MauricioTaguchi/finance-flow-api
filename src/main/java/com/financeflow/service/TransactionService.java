package com.financeflow.service;

import com.financeflow.entity.Transaction;
import com.financeflow.event.TransactionCreatedEvent;
import com.financeflow.factory.NotificationFactory;
import com.financeflow.repository.TransactionRepository;
import com.financeflow.security.CurrentPrincipal;
import com.financeflow.security.TokenCodec;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Service
public class TransactionService {

    private final TransactionRepository repository;
    private final ApplicationEventPublisher eventPublisher;
    private final CurrentPrincipal current;
    private final NotificationFactory notifications;

    public TransactionService(
            TransactionRepository repository,
            ApplicationEventPublisher eventPublisher,
            CurrentPrincipal current,
            NotificationFactory notifications
    ) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.current = current;
        this.notifications = notifications;
    }

    public record Registration(Transaction transaction, boolean replayed) { }

    @Transactional
    public Registration create(
            String description,
            BigDecimal value,
            String category,
            String notificationType,
            String key
    ) {
        Transaction transaction = new Transaction(
                current.require().id(),
                description,
                value,
                category,
                LocalDateTime.now()
        );

        // Reject an unknown channel while the request can still fail without a write.
        var channel = notifications.getStrategy(notificationType);
        if (key != null && !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new IllegalArgumentException("Idempotency-Key inválida.");
        }
        var ownerId = current.lockActive().getId();
        if (key != null) {
            String hash = TokenCodec.hash("tx:" + ownerId + ":" + key);
            var previous = repository.findByOwnerIdAndRetryKeyHash(ownerId, hash);
            if (previous.isPresent()) {
                if (!previous.get().matchesRetry(transaction, channel.getType())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Chave usada em outra transação.");
                }
                return new Registration(previous.get(), true);
            }
            transaction.rememberRetry(hash, channel.getType());
        }
        Transaction savedTransaction = repository.save(transaction);

        eventPublisher.publishEvent(new TransactionCreatedEvent(channel));

        return new Registration(savedTransaction, false);
    }

    @Transactional(readOnly = true)
    public List<Transaction> findAll() {
        return repository.findByOwnerIdOrderByIdDesc(current.require().id());
    }

    @Transactional(readOnly = true)
    public Transaction findById(Long id) {
        return repository.findByIdAndOwnerId(id, current.require().id())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Transação não encontrada."
                ));
    }
}
