package com.financeflow.security;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

@Component
@Lazy(false)
public class BootstrapAdministrator implements SmartInitializingSingleton {
    private final PrincipalAdministration administration;
    private final String username;
    private final String token;

    public BootstrapAdministrator(PrincipalAdministration administration,
            @Value("${app.bootstrap.admin-username}") String username,
            @Value("${app.bootstrap.admin-token}") String token) {
        this.administration = administration;
        this.username = username;
        this.token = token;
    }

    // Finish the bootstrap transaction before the embedded server accepts requests.
    @Override
    public void afterSingletonsInstantiated() {
        administration.bootstrap(username, token);
    }
}
