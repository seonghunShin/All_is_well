package com.alliswell.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
class ManagedAdminSetup implements ApplicationRunner {
    private final Accounts accounts;
    private final String adminId;
    private final String password;

    ManagedAdminSetup(Accounts accounts, @Value("${ADMIN_ID:}") String adminId,
            @Value("${ADMIN_PASSWORD:}") String password) {
        this.accounts = accounts;
        this.adminId = adminId;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        accounts.configureAdmin(adminId, password);
    }
}
