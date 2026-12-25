package com.aryan.vaultpay.payment;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@OpenAPIDefinition(info = @Info(
        title = "VaultPay Payment & Razorpay Webhook API",
        version = "v1",
        description = "Create Razorpay orders in INR and process payment capture and failure webhooks with configurable HMAC verification."
))
@SpringBootApplication
public class PaymentServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(PaymentServiceApplication.class, args);
    }
}
