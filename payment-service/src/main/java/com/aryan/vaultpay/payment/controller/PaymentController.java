package com.aryan.vaultpay.payment.controller;

import com.aryan.vaultpay.payment.dto.CreatePaymentRequest;
import com.aryan.vaultpay.payment.dto.PaymentOrderResponse;
import com.aryan.vaultpay.payment.service.PaymentService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.razorpay.RazorpayException;
import org.springframework.beans.factory.annotation.Value;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
@Slf4j
public class PaymentController {

    private final PaymentService paymentService;
    private final ObjectMapper objectMapper;

    @Value("${razorpay.webhook-secret}")
    private String webhookSecret;

    // Create Razorpay payment order
    @PostMapping("/create-order")
    public ResponseEntity<PaymentOrderResponse> createPaymentOrder(
            @Valid @RequestBody CreatePaymentRequest request)
            throws RazorpayException {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(paymentService.createPaymentOrder(request));
    }

    // Razorpay webhook endpoint
    @PostMapping("/webhook")
    public ResponseEntity<String> handleWebhook(
            @RequestBody byte[] body,
            @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature)
            throws GeneralSecurityException {
        if (!webhookSecret.isBlank() && !validSignature(body, signature)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid webhook signature");
        }
        Map<String, Object> payload;
        try {
            payload = objectMapper.readValue(body, new TypeReference<>() {});
        } catch (IOException e) {
            return ResponseEntity.badRequest().body("Invalid webhook payload");
        }
        if (payload == null) {
            return ResponseEntity.badRequest().body("Invalid webhook payload");
        }
        paymentService.handleWebhook(payload);
        return ResponseEntity.ok("Webhook processed");
    }

    private boolean validSignature(byte[] body, String signature) throws GeneralSecurityException {
        if (signature == null || signature.length() != 64) {
            return false;
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        try {
            return MessageDigest.isEqual(mac.doFinal(body), HexFormat.of().parseHex(signature));
        } catch (IllegalArgumentException malformedHex) {
            return false;
        }
    }
}
