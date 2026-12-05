package com.commerceai.security;

import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.Optional;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

public final class SecurityFixtures {
    private SecurityFixtures() {}

    public static RequestPostProcessor merchant(String tenantId) {
        return user(new AccountPrincipal(access(tenantId, false), "unused-test-hash"));
    }

    public static RequestPostProcessor merchantMustChangePassword(String tenantId) {
        return user(new AccountPrincipal(access(tenantId, true), "unused-test-hash"));
    }

    public static void stubMerchant(AccountCredentialsRepository accounts, String tenantId) {
        var access = access(tenantId, false);
        when(accounts.findAccess(access.username())).thenReturn(Optional.of(access));
    }

    private static AccountCredentialsRepository.Access access(String tenantId, boolean mustChangePassword) {
        String shopName = switch (tenantId) {
            case "a" -> "青屿文具";
            case "b" -> "山岚杂货";
            default -> throw new IllegalArgumentException("Unknown fixture shop " + tenantId);
        };
        return new AccountCredentialsRepository.Access("merchant-" + tenantId, tenantId, shopName,
                AccountCredentialsRepository.Access.MERCHANT, true, true, mustChangePassword, 0, 0);
    }
}
