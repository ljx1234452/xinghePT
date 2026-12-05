package com.commerceai.security;

import com.commerceai.order.CustomerAccounts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** Builds a new customer-only authentication context after the account transaction is committed. */
@Component
public class CustomerOtpAuthenticator {
    private final CustomerAccounts accounts;
    private final SessionAuthenticationStrategy strategy;

    public CustomerOtpAuthenticator(CustomerAccounts accounts, SessionAuthenticationStrategy strategy) {
        this.accounts = accounts; this.strategy = strategy;
    }

    public LoginResult authenticate(String email, HttpServletRequest request, HttpServletResponse response) {
        String normalized = com.commerceai.order.CustomerEmailOtpService.normalizeEmail(email);
        UserDetails target = accounts.loadCustomerByEmail(normalized);
        if (target == null) target = accounts.createEmailCustomer(normalized); // proxy commits the independent account transaction here
        if (!target.isEnabled()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "账号暂不可用。");

        Authentication current = SecurityContextHolder.getContext().getAuthentication();
        if (current != null && current.isAuthenticated() && current.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_CUSTOMER".equals(authority.getAuthority()))) {
            if (!accounts.sessionActive(current.getPrincipal())) {
                SessionScope.CUSTOMER.end(request, response, current);
                SecurityContextHolder.clearContext();
            } else if (!current.getName().equals(target.getUsername())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请先退出当前顾客账号，再登录其他账号。");
            }
        }

        var authentication = UsernamePasswordAuthenticationToken.authenticated(target, null, target.getAuthorities());
        authentication.setDetails(Map.of("loginMethod", "email_otp"));
        strategy.onAuthentication(authentication, request, response);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        SessionScope.CUSTOMER.context().saveContext(context, request, response);
        CsrfToken token = SessionScope.CUSTOMER.csrf().generateToken(request);
        SessionScope.CUSTOMER.csrf().saveToken(token, request, response);
        String customerId = target.getUsername();
        String nickname = accounts.nickname(customerId);
        String savedEmail = accounts.email(customerId);
        return new LoginResult(customerId, nickname, savedEmail, mask(savedEmail), token.getHeaderName(), token.getParameterName(), token.getToken());
    }

    private static String mask(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        if (at < 1) return "***";
        return email.substring(0, 1) + "***" + email.substring(at);
    }

    public record LoginResult(String customerId, String nickname, String email, String maskedEmail,
                              String csrfHeader, String csrfParameter, String csrfToken) {}
}
