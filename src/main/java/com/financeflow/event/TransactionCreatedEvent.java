package com.financeflow.event;

import com.financeflow.strategy.NotificationStrategy;

public record TransactionCreatedEvent(NotificationStrategy channel) {
}
