package com.aryan.vaultpay.fraud.service;

import com.aryan.vaultpay.fraud.client.AccountServiceClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FraudDetectionServiceTest {
    @Mock AccountServiceClient accounts;
    @Mock KafkaTemplate<String, Object> kafka;
    @Mock RedisTemplate<String, String> redis;
    @Mock ValueOperations<String, String> values;
    private FraudDetectionService fraud;

    @BeforeEach
    void setup() {
        fraud = new FraudDetectionService(accounts, kafka, redis);
        ReflectionTestUtils.setField(fraud, "maxTransactionsPerMinute", 5);
        ReflectionTestUtils.setField(fraud, "suspiciousAmountMultiplier", 3.0);
        ReflectionTestUtils.setField(fraud, "maxBalancePercentage", 0.90);
        when(accounts.getBalance("A")).thenReturn(new BigDecimal("100"));
        when(redis.opsForValue()).thenReturn(values);
    }

    private void check(long count, String amount) {
        when(values.increment("fraud:velocityA")).thenReturn(count);
        fraud.checkTransaction(Map.of("transactionId", "tx", "senderAccountNumber", "A", "amount", amount));
    }

    private void expectVerification(String amount, String reason) {
        verify(kafka).send("verification.required", "tx", Map.of("transactionId", "tx",
                "accountNumber", "A", "amount", new BigDecimal(amount), "reason", reason));
        verifyNoMoreInteractions(kafka);
    }

    @Test
    void sixthTransferExceedsVelocityBeforeAverageCheck() {
        check(6, "10");
        expectVerification("10", "Too many transactions in 60 seconds  - Velocity limit exceeded");
        verify(values, never()).get(anyString());
    }

    @Test
    void amountAboveTripleThePreviousAverageTriggersVerification() {
        when(values.get("fraud:avg_amountA")).thenReturn("10");
        check(2, "32");
        expectVerification("32", "Unusual transaction amount  - exceeds 3x your average");
        verify(values).set("fraud:avg_amountA", "21.00");
    }

    @Test
    void firstTransferAboveNinetyPercentTriggersBalanceRule() {
        check(1, "90.01");
        verify(redis).expire("fraud:velocityA", 60, TimeUnit.SECONDS);
        verify(values).set("fraud:avg_amountA", "90.01");
        expectVerification("90.01", "Transaction exceed 90% of account balance");
    }

    @Test
    void exactThresholdsRemainClean() {
        when(values.get("fraud:avg_amountA")).thenReturn("30");
        check(5, "90");
        verify(kafka).send(eq("fraud.check.clean"), eq("tx"), argThat(event ->
                event instanceof Map<?, ?> m && "tx".equals(m.get("transactionId"))
                        && Boolean.FALSE.equals(m.get("isFraud")) && m.containsKey("reason")
                        && m.get("reason") == null));
        verifyNoMoreInteractions(kafka);
    }
}
