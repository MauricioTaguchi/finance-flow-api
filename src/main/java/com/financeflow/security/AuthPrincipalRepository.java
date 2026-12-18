package com.financeflow.security;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import java.util.Optional;
import java.util.UUID;

public interface AuthPrincipalRepository extends JpaRepository<AuthPrincipal, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from AuthPrincipal p where p.id = ?1")
    Optional<AuthPrincipal> lockById(UUID id);

    Optional<AuthPrincipal> findByTokenHashAndActiveTrue(String tokenHash);
    boolean existsByUsername(String username);
    long countByRoleAndActiveTrueAndTokenHashIsNotNull(PrincipalRole role);
}
