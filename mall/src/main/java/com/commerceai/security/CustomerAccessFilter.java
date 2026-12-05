package com.commerceai.security;

import com.commerceai.order.CustomerAccounts;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 顾客端请求的实时会话有效性复核过滤器。
 * 除公开的 CSRF 获取与注册接口外，每次请求校验顾客账号是否仍处于启用状态且 {@code session_version} 未变更；
 * 若平台管理员封禁顾客或重置其密码，则仅注销 {@link SessionScope#CUSTOMER} 作用域并返回 401。
 */
final class CustomerAccessFilter extends OncePerRequestFilter {
    private static final PathPatternRequestMatcher.Builder PATHS = PathPatternRequestMatcher.withDefaults();
    static final PathPatternRequestMatcher CSRF = PATHS.matcher(HttpMethod.GET, "/api/customer/csrf");
    static final PathPatternRequestMatcher REGISTER = PATHS.matcher(HttpMethod.POST, "/api/customer/register");
    static final PathPatternRequestMatcher CAPTCHA = PATHS.matcher(HttpMethod.GET, "/api/customer/auth/captcha");
    static final PathPatternRequestMatcher EMAIL_SEND = PATHS.matcher(HttpMethod.POST, "/api/customer/auth/email/send");
    static final PathPatternRequestMatcher EMAIL_VERIFY = PATHS.matcher(HttpMethod.POST, "/api/customer/auth/email/verify");
    private final ObjectProvider<CustomerAccounts> accounts;

    CustomerAccessFilter(ObjectProvider<CustomerAccounts> accounts) {
        this.accounts = accounts;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        String path = uri != null && context != null && uri.startsWith(context) ? uri.substring(context.length()) : uri;
        boolean publicAuth = "/api/customer/auth/captcha".equals(path) && HttpMethod.GET.matches(request.getMethod())
                || ("/api/customer/auth/email/send".equals(path) || "/api/customer/auth/email/verify".equals(path))
                && HttpMethod.POST.matches(request.getMethod());
        return CSRF.matches(request) || REGISTER.matches(request) || CAPTCHA.matches(request)
                || EMAIL_SEND.matches(request) || EMAIL_VERIFY.matches(request) || publicAuth;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        var repository = accounts.getIfAvailable();
        if (authentication == null || repository == null || !repository.sessionActive(authentication.getPrincipal())) {
            SessionScope.CUSTOMER.end(request, response, authentication);
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        chain.doFilter(request, response);
    }
}
