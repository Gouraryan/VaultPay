package com.aryan.vaultpay.transaction.repository;

import com.aryan.vaultpay.transaction.model.Transaction;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface TransactionRepository extends JpaRepository<Transaction, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Transaction> findForUpdateById(String id);

    List<Transaction> findBySenderAccountNumberOrderByCreatedAtDesc(String accountNumber);

}
