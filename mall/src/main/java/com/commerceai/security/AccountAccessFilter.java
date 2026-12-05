package com.commerceai.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 平台治理端与商家端请求的实时访问复核过滤器（挂载在 {@code AuthorizationFilter} 之后）。
 * <p>
 * 核心职责：
 * 1. 每次请求实时回查数据库，比对 {@link AccountPrincipal} 中的账号 {@code sessionVersion} 与店铺 {@code shopAccessVersion}；
 *    一旦账号被停用、密码被重置或所属店铺被关停，立即清理当前作用域会话并返回 401；
 * 2. 商家端支持通过 {@code X-Expected-Tenant} 请求头防止多标签页切换账号后误操作其他租户数据；
 * 3. 处于临时密码（{@code mustChangePassword}）状态的商家仅放行会话查询与改密接口，其余业务接口统一拦截为 403；
 * 4. 校验通过后将 {@link MerchantIdentity} 绑定到当前请求属性，供下游 Controller 直接提取租户上下文。
 */
final class AccountAccessFilter extends OncePerRequestFilter {
    private static final PathPatternRequestMatcher.Builder PATHS = PathPatternRequestMatcher.withDefaults();
    static final RequestMatcher MERCHANT_API = PATHS.matcher("/api/merchant/**");
    static final RequestMatcher PLATFORM_API = PATHS.matcher("/api/platform/**");
    static final RequestMatcher PLATFORM_CSRF = PATHS.matcher(HttpMethod.GET, "/api/platform/csrf");
    private static final RequestMatcher MERCHANT_SESSION = PATHS.matcher(HttpMethod.GET, "/api/merchant/session");
    private static final RequestMatcher CHANGE_PASSWORD = PATHS.matcher(HttpMethod.POST, "/api/merchant/session/password");
    private final AccountCredentialsRepository accounts;
    private final SessionScope scope;

    AccountAccessFilter(AccountCredentialsRepository accounts, SessionScope scope) {
        this.accounts = accounts;
        this.scope = scope;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 平台端仅跳过公开的 CSRF 获取接口；商家链涵盖静态页与公开 API，仅对 /api/merchant/** 执行复核。
        return scope == SessionScope.PLATFORM ? PLATFORM_CSRF.matches(request) : !MERCHANT_API.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        var access = authentication != null && authentication.getPrincipal() instanceof AccountPrincipal principal
                ? accounts.findAccess(principal.getUsername()).filter(principal::matches).orElse(null)
                : null;
        // 版本号失配或账号/店铺已被禁用：仅清除当前端的会话状态，保留同浏览器其他端的登录态
        if (access == null) {
            scope.end(request, response, authentication);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        if (scope == SessionScope.MERCHANT) {
            // 前端传入期望租户头时，防止同一浏览器切换商家登录态后跨店串写
            String expectedTenant = request.getHeader("X-Expected-Tenant");
            if (expectedTenant != null && !expectedTenant.equals(access.shopId())) {
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            // 首次登录或重置密码后未完成改密前，锁定除会话读取与改密以外的一切商家后台接口
            if (access.mustChangePassword() && !MERCHANT_SESSION.matches(request) && !CHANGE_PASSWORD.matches(request)) {
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
            MerchantIdentity.bind(request, access);
        }
        chain.doFilter(request, response);
    }
}
