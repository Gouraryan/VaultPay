package com.aryan.vaultpay.transaction;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

@OpenAPIDefinition(info = @Info(
        title = "VaultPay Transaction & SAGA Orchestration API",
        version = "v1",
        description = "Initiate transfers with optional idempotency keys, track SAGA status, review history, and verify fraud challenges by OTP."
))
@SpringBootApplication
@EnableFeignClients
public class TransactionServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(TransactionServiceApplication.class, args);
    }
}
