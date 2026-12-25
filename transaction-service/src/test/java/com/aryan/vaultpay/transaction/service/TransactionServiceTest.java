package com.aryan.vaultpay.transaction.service;

import com.aryan.vaultpay.transaction.client.AccountServiceClient;
import com.aryan.vaultpay.transaction.dto.TransferRequest;
import com.aryan.vaultpay.transaction.event.TransactionCompletedEvent;
import com.aryan.vaultpay.transaction.event.TransactionInitiatedEvent;
import com.aryan.vaultpay.transaction.model.Transaction;
import com.aryan.vaultpay.transaction.model.TransactionStatus;
import com.aryan.vaultpay.transaction.repository.TransactionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.aryan.vaultpay.transaction.model.TransactionStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TransactionServiceTest {
    private static final String KEY = "idempotency:transfer:retry";
    private static final String OTP_KEY = "verification:otpt1";
    private static final Duration TTL = Duration.ofHours(24);
    @Mock TransactionRepository repository;
    @Mock AccountServiceClient accounts;
    @Mock KafkaTemplate<String, Object> kafka;
    @Mock RedisTemplate<String, String> redis;
    @Mock ValueOperations<String, String> values;
    private TransactionService service;
    private final TransferRequest request = new TransferRequest("A", "B", BigDecimal.TEN, "rent");

    @BeforeEach
    void setup() {
        service = new TransactionService(repository, accounts, kafka, redis,
                new ObjectMapper().findAndRegisterModules());
    }

    private void stubInsert() {
        when(repository.save(any(Transaction.class))).thenAnswer(call -> {
            Transaction tx = call.getArgument(0);
            tx.setId("t1");
            tx.setCreatedAt(LocalDateTime.now());
            return tx;
        });
    }

    @Test
    void createsTransferWithoutRedisWhenNoKeyIsProvided() {
        stubInsert();
        var result = service.transfer(request, null);
        assertThat(result.getStatus()).isEqualTo(PROCESSING);
        assertThat(result.getReferenceNumber()).isNotBlank();
        verify(accounts).deductBalance("A", BigDecimal.TEN);
        verify(kafka).send("transaction.initiated", "t1",
                new TransactionInitiatedEvent("t1", "A", "B", BigDecimal.TEN, "rent"));
        verifyNoInteractions(redis);
    }

    @Test
    void reservesBeforeDebitAndReplaysOriginalSnapshotOnlyForSameRequest() {
        stubInsert();
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(KEY, "IN_PROGRESS", TTL)).thenReturn(true, false);
        var original = service.transfer(request, "retry");
        var order = inOrder(values, accounts);
        order.verify(values).setIfAbsent(KEY, "IN_PROGRESS", TTL);
        order.verify(accounts).deductBalance("A", BigDecimal.TEN);
        var cached = ArgumentCaptor.forClass(String.class);
        order.verify(values).set(eq(KEY), cached.capture(), eq(TTL));
        when(values.get(KEY)).thenReturn(cached.getValue());
        assertThat(service.transfer(request, "retry")).isEqualTo(original);

        request.setAmount(BigDecimal.ONE);
        assertConflict(() -> service.transfer(request, "retry"));
        verify(accounts).deductBalance("A", BigDecimal.TEN);
        verify(repository).save(any(Transaction.class));
        verify(kafka).send(eq("transaction.initiated"), eq("t1"), any(TransactionInitiatedEvent.class));
        verifyNoMoreInteractions(accounts, repository, kafka);
    }

    @Test
    void concurrentRetryCannotDebit() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(KEY, "IN_PROGRESS", TTL)).thenReturn(false);
        when(values.get(KEY)).thenReturn("IN_PROGRESS");
        assertConflict(() -> service.transfer(request, "retry"));
        verifyNoInteractions(accounts, repository, kafka);
    }

    private Transaction transaction(TransactionStatus status) {
        Transaction tx = new Transaction();
        tx.setId("t1");
        tx.setSenderAccountNumber("A");
        tx.setReceiverAccountNumber("B");
        tx.setAmount(BigDecimal.TEN);
        tx.setStatus(status);
        return tx;
    }

    @Test
    void generatesSixDigitOtpWithFiveMinuteExpiry() {
        var tx = transaction(PROCESSING);
        when(repository.findById("t1")).thenReturn(Optional.of(tx));
        when(redis.opsForValue()).thenReturn(values);
        var consumer = new TransactionEventConsumer(repository, redis, service, kafka);
        consumer.consumeVerificationRequired(Map.of("transactionId", "t1", "accountNumber", "A",
                "amount", BigDecimal.TEN, "reason", "velocity"));
        var otp = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(OTP_KEY), otp.capture(), eq(5L), eq(TimeUnit.MINUTES));
        assertThat(otp.getValue()).matches("[0-9]{6}");
        assertThat(tx.getStatus()).isEqualTo(PENDING_VERIFICATION);
        verify(kafka).send("transaction.otp.generated", "t1", Map.of("transactionId", "t1",
                "accountNumber", "A", "amount", BigDecimal.TEN, "reason", "velocity", "otp", otp.getValue()));
    }

    private void pending(String storedOtp) {
        when(repository.findForUpdateById("t1")).thenReturn(Optional.of(transaction(PENDING_VERIFICATION)));
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(OTP_KEY)).thenReturn(storedOtp);
    }

    @Test
    void correctOtpCompletesOnlyOnce() {
        pending("123456");
        assertThat(service.verifyOTP("t1", "123456").getStatus()).isEqualTo(COMPLETED);
        assertConflict(() -> service.verifyOTP("t1", "123456"));
        verify(redis).delete(OTP_KEY);
        verify(kafka).send(eq("transaction.completed"), eq("t1"), any(TransactionCompletedEvent.class));
        verifyNoInteractions(accounts);
    }

    @Test
    void wrongOtpBlocksAndRefundsOnlyOnce() {
        pending("123456");
        assertThat(service.verifyOTP("t1", "999999").getStatus()).isEqualTo(FLAGGED);
        assertConflict(() -> service.verifyOTP("t1", "999999"));
        verify(redis).delete(OTP_KEY);
        verify(accounts).creditBalance("A", BigDecimal.TEN);
        verify(kafka).send(eq("fraud.detected"), eq("A"), anyMap());
        verify(kafka).send(eq("transaction.refunded"), eq("t1"), anyMap());
    }

    @Test
    void expiredOtpRefundsWithoutBlocking() {
        pending(null);
        assertThat(service.verifyOTP("t1", "123456").getStatus()).isEqualTo(FLAGGED);
        verify(accounts).creditBalance("A", BigDecimal.TEN);
        verify(kafka).send(eq("transaction.refunded"), eq("t1"), anyMap());
        verifyNoMoreInteractions(kafka);
    }

    @ParameterizedTest
    @EnumSource(value = TransactionStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "PENDING_VERIFICATION")
    void rejectsEveryOtherStatusBeforeReadingOtp(TransactionStatus status) {
        when(repository.findForUpdateById("t1")).thenReturn(Optional.of(transaction(status)));
        assertConflict(() -> service.verifyOTP("t1", "123456"));
        verifyNoInteractions(redis, accounts, kafka);
        verify(repository, never()).save(any(Transaction.class));
    }

    private void assertConflict(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }
}
