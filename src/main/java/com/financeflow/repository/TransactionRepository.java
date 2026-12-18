package com.financeflow.repository;

import com.financeflow.entity.Transaction;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.repository.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TransactionRepository extends Repository<Transaction, Long> {
    Transaction save(Transaction transaction);
    Slice<Transaction> findByOwnerIdOrderByIdDesc(UUID ownerId, Pageable page);
    List<Transaction> findByOwnerIdOrderByIdDesc(UUID ownerId);
    Optional<Transaction> findByIdAndOwnerId(Long id, UUID ownerId);
    Optional<Transaction> findByOwnerIdAndRetryKeyHash(UUID ownerId, String retryKeyHash);
}
