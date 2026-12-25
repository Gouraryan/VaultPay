package com.aryan.vaultpay.notification.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationServiceTest {
    private final NotificationService service = new NotificationService();
    private final Logger logger = (Logger) LoggerFactory.getLogger(NotificationService.class);
    private final ListAppender<ILoggingEvent> alerts = new ListAppender<>();

    @BeforeEach
    void captureAlerts() {
        alerts.start();
        logger.addAppender(alerts);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(alerts);
        alerts.stop();
    }

    private String output() {
        return String.join("\n", alerts.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
    }

    @Test
    void otpIncludesReasonAmountAndExpiry() {
        service.consumeOtpGenerated(Map.of("accountNumber", "A1", "transactionId", "tx",
                "reason", "Velocity exceeded", "otp", "123456", "amount", "25.50"));
        assertThat(output()).contains("Account : A1", "VERIFICATION REQUIRED", "Velocity exceeded",
                "25.50", "Your OTP is: 123456", "Valid for 5 minutes");
    }

    @Test
    void transferAlertsBothPartiesInTheCorrectDirection() {
        service.consumeTransactionCompleted(Map.of("senderAccountNumber", "A1",
                "receiverAccountNumber", "B2", "amount", "42"));
        assertThat(output()).containsSubsequence("Account : A1", "DEBIT ALERT", "42 debited from account A1",
                "Account : B2", "CREDIT ALERT", "42 credited to account B2");
    }

    @Test
    void fraudReportsBlockedAccountAndReason() {
        service.consumeFraudDetected(Map.of("accountNumber", "A1", "reason", "Wrong OTP"));
        assertThat(output()).contains("Account : A1", "ACCOUNT BLOCKED", "Wrong OTP");
    }

    @Test
    void refundAlertsSender() {
        service.consumeTransactionRefunded(Map.of("senderAccountNumber", "A1",
                "amount", "18.50", "reason", "OTP expired"));
        assertThat(output()).contains("Account : A1", "REFUND PROCESSED", "OTP expired",
                "18.50 has been refunded to account A1");
    }

    @Test
    void paymentSuccessIncludesProviderId() {
        service.consumePaymentCompleted(Map.of("accountNumber", "A1", "amount", "40",
                "razorpayPaymentId", "pay_42"));
        assertThat(output()).contains("Account : A1", "PAYMENT SUCCESSFUL", "40", "pay_42");
    }

    @Test
    void paymentFailureAlertsAccountHolder() {
        service.consumePaymentFailed(Map.of("accountNumber", "A1", "amount", "40"));
        assertThat(output()).contains("Account : A1", "PAYMENT FAILED", "40 could not be processed");
    }
}
