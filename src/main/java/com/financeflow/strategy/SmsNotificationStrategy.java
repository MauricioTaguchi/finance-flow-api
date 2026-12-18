package com.financeflow.strategy;

import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class SmsNotificationStrategy implements NotificationStrategy {
    private static final Logger LOGGER = LoggerFactory.getLogger(SmsNotificationStrategy.class);

    @Override
    public void send() {
        LOGGER.info("[SMS] Notificação simulada após confirmação da transação.");
    }

    @Override
    public String getType() {
        return "SMS";
    }
}
