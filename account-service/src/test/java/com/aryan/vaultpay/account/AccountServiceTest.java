package com.aryan.vaultpay.account;

import com.aryan.vaultpay.account.dto.CreateAccountRequest;
import com.aryan.vaultpay.account.model.AccountStatus;
import com.aryan.vaultpay.account.model.AccountType;
import com.aryan.vaultpay.account.service.AccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:accounts;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.kafka.listener.auto-startup=false"
})
class AccountServiceTest {
    @Autowired
    private AccountService accounts;

    @Test
    void creditsCompletedTransactionAndBlocksAccountOnFraud() {
        var request = new CreateAccountRequest("Test User", "test@example.com",
                "1234567890", AccountType.SAVINGS, new BigDecimal("100.00"));
        String number = accounts.createAccount(request).getAccountNumber();

        accounts.consumeTransactionCompleted(Map.of("receiverAccountNumber", number, "amount", "12.50"));
        assertThat(accounts.getBalance(number)).isEqualByComparingTo("112.50");

        accounts.consumeFraudDetected(Map.of("accountNumber", number));
        assertThat(accounts.getAccount(number).getStatus()).isEqualTo(AccountStatus.BLOCKED);
    }
}
