package com.aryan.vaultpay.payment.service;

import com.aryan.vaultpay.payment.controller.PaymentController;
import com.aryan.vaultpay.payment.dto.CreatePaymentRequest;
import com.aryan.vaultpay.payment.dto.PaymentOrderResponse;
import com.aryan.vaultpay.payment.model.Payment;
import com.aryan.vaultpay.payment.model.PaymentStatus;
import com.aryan.vaultpay.payment.repository.PaymentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.razorpay.Order;
import com.razorpay.OrderClient;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {
    private static final String URL = "/api/v1/payments/webhook";
    private static final String HEADER = "X-Razorpay-Signature";
    private static final String CAPTURED = """
            {"event": "payment.captured", "payload":{"payment":{"entity":{"order_id":"ord1","id":"pay1"}}}}""";
    private static final String FAILED = CAPTURED.replace("captured", "failed");
    // Independently computed over the exact UTF-8 fixtures with key "test-secret".
    private static final String CAPTURE_SIGNATURE = "92b0436fb1ba2db6b6d1e3a92766fda0b5c1f360f9a52e846bb2fc13622eb42b";
    private static final String FAIL_SIGNATURE = "a4d24dc13fbd736dee1f4161add755d95408434c18011f6508f3b6bf9bba3eec";
    private static final BigDecimal AMOUNT = new BigDecimal("12.34");

    @Mock PaymentRepository repository;
    @Mock KafkaTemplate<String, Object> kafka;
    @Mock OrderClient orders;
    private PaymentService service;

    @BeforeEach
    void setup() {
        service = new PaymentService(repository, kafka, orders);
        ReflectionTestUtils.setField(service, "keyId", "test-key");
    }

    private MockMvc mvc(String secret) {
        var controller = new PaymentController(service, new ObjectMapper());
        ReflectionTestUtils.setField(controller, "webhookSecret", secret);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void createsInrOrderInPaiseAndStoresOriginalAmount() throws Exception {
        Order order = mock(Order.class);
        when(order.get("id")).thenReturn("ord1");
        when(orders.create(any(JSONObject.class))).thenReturn(order);
        when(repository.save(any(Payment.class))).thenAnswer(call -> {
            Payment payment = call.getArgument(0);
            payment.setId("p1");
            return payment;
        });
        var result = service.createPaymentOrder(new CreatePaymentRequest("A", AMOUNT, "rent"));
        var request = ArgumentCaptor.forClass(JSONObject.class);
        verify(orders).create(request.capture());
        assertThat(request.getValue().getInt("amount")).isEqualTo(1234);
        assertThat(request.getValue().getString("currency")).isEqualTo("INR");
        assertThat(request.getValue().getString("receipt")).startsWith("rcpt_");
        var saved = ArgumentCaptor.forClass(Payment.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(saved.getValue().getAmount()).isEqualTo(AMOUNT);
        assertThat(result).isEqualTo(new PaymentOrderResponse("p1", "ord1", AMOUNT, "INR", "test-key", "CREATED"));
        verifyNoInteractions(kafka);
    }

    private Payment existingPayment() {
        Payment payment = new Payment();
        payment.setId("p1");
        payment.setAccountNumber("A");
        payment.setAmount(AMOUNT);
        payment.setStatus(PaymentStatus.CREATED);
        when(repository.findByRazorpayOrderId("ord1")).thenReturn(Optional.of(payment));
        return payment;
    }

    @Test
    void signedCaptureCompletesAndPublishes() throws Exception {
        Payment payment = existingPayment();
        mvc("test-secret").perform(post(URL).contentType("application/json").content(CAPTURED)
                .header(HEADER, CAPTURE_SIGNATURE)).andExpect(status().isOk());
        verify(repository).save(payment);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(payment.getRazorpayPaymentId()).isEqualTo("pay1");
        verify(kafka).send("payment.completed", "p1", Map.of("paymentId", "p1", "accountNumber", "A",
                "amount", AMOUNT, "razorpayPaymentId", "pay1"));
        verifyNoMoreInteractions(kafka);
    }

    @Test
    void signedFailureStoresReasonAndPublishes() throws Exception {
        Payment payment = existingPayment();
        mvc("test-secret").perform(post(URL).contentType("application/json").content(FAILED)
                .header(HEADER, FAIL_SIGNATURE)).andExpect(status().isOk());
        verify(repository).save(payment);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureReason()).isEqualTo("Payment failed via Razorpay");
        verify(kafka).send("payment.failed", "p1", Map.of("paymentId", "p1", "accountNumber", "A",
                "amount", AMOUNT, "reason", "Payment failed via Razorpay"));
        verifyNoMoreInteractions(kafka);
    }

    @Test
    void missingMalformedOrMismatchedSignaturesHaveNoSideEffects() throws Exception {
        var client = mvc("test-secret");
        client.perform(post(URL).content(CAPTURED)).andExpect(status().isUnauthorized());
        client.perform(post(URL).content(CAPTURED).header(HEADER, "z".repeat(64))).andExpect(status().isUnauthorized());
        client.perform(post(URL).content(CAPTURED).header(HEADER, FAIL_SIGNATURE)).andExpect(status().isUnauthorized());
        client.perform(post(URL).content(CAPTURED + " ").header(HEADER, CAPTURE_SIGNATURE))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(repository, kafka);
    }

    @Test
    void blankLocalSecretAllowsUnsignedWebhook() throws Exception {
        Payment payment = existingPayment();
        mvc("").perform(post(URL).content(CAPTURED)).andExpect(status().isOk());
        verify(repository).save(payment);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
    }
}
