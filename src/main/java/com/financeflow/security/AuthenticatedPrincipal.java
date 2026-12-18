package com.financeflow.security;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.UUID;

public record AuthenticatedPrincipal(UUID id, String username, PrincipalRole role, @JsonIgnore String tokenHash) {
    @Override public String toString() { return "AuthenticatedPrincipal[id=" + id + ", role=" + role + "]"; }
}
