package com.financeflow.security;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
public class CurrentPrincipal {
    private final AuthPrincipalRepository principals;

    public CurrentPrincipal(AuthPrincipalRepository principals) {
        this.principals = principals;
    }

    // Serialize retries and case creation only for this account. Recheck a token
    // that might have been rotated while this request waited for the row lock.
    public AuthPrincipal lockActive() {
        var identity = require();
        return principals.lockById(identity.id())
            .filter(p -> p.isActive() && p.getRole() == identity.role()
                    && identity.tokenHash().equals(p.getTokenHash()))
            .orElseThrow(() -> new AccessDeniedException("Access denied."));
    }

    public AuthenticatedPrincipal require() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AuthenticatedPrincipal principal)) {
            throw new AuthenticationCredentialsNotFoundException("Authentication required.");
        }
        return principal;
    }
}
