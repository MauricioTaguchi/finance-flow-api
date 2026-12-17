package com.financeflow.event;

import com.financeflow.entity.Transaction;
import com.financeflow.strategy.NotificationStrategy;

public record TransactionCreatedEvent(
        Transaction transaction,
        NotificationStrategy channel
) {
}
