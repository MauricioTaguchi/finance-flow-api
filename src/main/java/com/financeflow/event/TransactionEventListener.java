package com.financeflow.event;

import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@EnableScheduling
public class TransactionEventListener {
    private final NotificationOutbox outbox;

    public TransactionEventListener(NotificationOutbox outbox) {
        this.outbox = outbox;
    }

    // Normally the service has already committed and returned its connection.
    // When a caller owns a wider transaction, wait for its successful commit.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handle(TransactionCreatedEvent event) {
        outbox.deliver(event.transactionId());
    }

    @Scheduled(initialDelayString = "${app.outbox.poll-delay:PT10S}",
               fixedDelayString = "${app.outbox.poll-delay:PT10S}")
    public void retryDueNotifications() {
        outbox.drain();
    }
}
