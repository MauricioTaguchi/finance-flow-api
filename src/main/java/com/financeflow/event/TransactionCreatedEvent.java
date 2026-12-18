package com.financeflow.event;

/** A wake-up signal. The database holds the work, including the selected channel. */
public record TransactionCreatedEvent(long transactionId) {
}
