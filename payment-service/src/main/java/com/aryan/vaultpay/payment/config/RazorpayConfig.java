package com.aryan.vaultpay.payment.config;

import com.razorpay.OrderClient;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RazorpayConfig {
    @Bean
    OrderClient razorpayOrders(@Value("${razorpay.key-id}") String keyId,
                               @Value("${razorpay.key-secret}") String secret) throws RazorpayException {
        return new RazorpayClient(keyId, secret).orders;
    }
}
