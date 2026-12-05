package com.commerceai.security;

import com.commerceai.order.CustomerAccounts;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import static com.commerceai.MallEntryController.MERCHANT_PAGE;
import static com.commerceai.security.AccountAccessFilter.MERCHANT_API;
import static com.commerceai.security.AccountAccessFilter.PLATFORM_API;
import static com.commerceai.security.AccountAccessFilter.PLATFORM_CSRF;
import static com.commerceai.security.AccountCredentialsRepository.Access.MERCHANT;
import static com.commerceai.security.AccountCredentialsRepository.Access.PLATFORM_ADMIN;

/**
 * 全局 Spring Security 多过滤链与密码编码安全配置。
 * <p>
 * 系统按路径优先级划分为 4 条独立的 {@link SecurityFilterChain}：
 * <ul>
 *   <li>{@code @Order(0)} {@link #internalToolsSecurity}：面向 AI 客服 Agent 内部工具接口（{@code /internal/mall-tools/**}），
 *       采用无状态（STATELESS）架构与常量时间比较的 Bearer 共享密钥鉴权，禁用 Session 与 CSRF；</li>
 *   <li>{@code @Order(1)} {@link #platformSecurity}：平台治理端（{@code /api/platform/**}），使用 {@link SessionScope#PLATFORM} 独立会话与 CSRF 作用域；</li>
 *   <li>{@code @Order(2)} {@link #customerSecurity}：顾客端（{@code /api/customer/**}），使用 {@link SessionScope#CUSTOMER} 独立会话与 CSRF 作用域；</li>
 *   <li>{@code @Order(3)} {@link #merchantSecurity}：兜底过滤链，保护商家后台 API（{@code /api/merchant/**}，使用 {@link SessionScope#MERCHANT}），
 *       同时放行前端静态资源与公开商城目录查询接口。</li>
 * </ul>
 * 三套有状态门户共享浏览器 Cookie，但依托 {@link SessionScope} 隔离各自的 SecurityContext 与 CSRF Token，
 * 配合 {@code changeSessionId()} 防止会话固定攻击，且单端登出不销毁底层 HttpSession，实现同浏览器三端共存登录。
 */
@Configuration
public class SecurityConfig {
    /** BCrypt 算法对明文输入存在 72 字节截断上限，统一按 UTF-8 字节长度显式拦截超长密码。 */
    private static final int PASSWORD_MAX_BYTES = 72;
    private static final String PLATFORM_LOGIN = "/api/platform/login";
    private static final String CUSTOMER_LOGIN = "/api/customer/login";
    private static final String MERCHANT_LOGIN = "/login";

    /**
     * 优先级 0：AI 客服内部工具调用安全链（{@code /internal/mall-tools/**}）。
     * 要求请求携带唯一且匹配的 Authorization Bearer 密钥，采用 {@link MessageDigest#isEqual} 防范时序侧信道攻击。
     */
    @Bean
    @Order(0)
    SecurityFilterChain internalToolsSecurity(HttpSecurity http,
            @Value("${xinghe.assistant.tools-secret:}") String secret) throws Exception {
        byte[] expected = ("Bearer " + secret).getBytes(StandardCharsets.UTF_8);
        Filter bearer = (request, response, chain) -> {
            var headers = ((jakarta.servlet.http.HttpServletRequest) request).getHeaders("Authorization");
            String supplied = headers.hasMoreElements() ? headers.nextElement() : "";
            if (secret.isBlank() || headers.hasMoreElements()
                    || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                ((HttpServletResponse) response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            chain.doFilter(request, response);
        };
        return http.securityMatcher("/internal/mall-tools/**")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable()).requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterBefore(bearer, AuthorizationFilter.class).build();
    }

    /** 优先级 1：平台管理员安全链（{@code /api/platform/**}），绑定独立会话作用域与登录限流。 */
    @Bean
    @Order(1)
    SecurityFilterChain platformSecurity(HttpSecurity http, AccountCredentialsRepository accounts,
                                         PasswordEncoder passwords, ObjectProvider<RedisLoginAttempts> attempts) throws Exception {
        var limit = new LoginLimitFilter(attempts, PLATFORM_LOGIN, "platform");
        return scoped(http.securityMatcher(PLATFORM_API), SessionScope.PLATFORM, accounts, passwords,
                accountUsers(accounts, PLATFORM_ADMIN))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PLATFORM_CSRF).permitAll()
                        .anyRequest().hasRole(PLATFORM_ADMIN))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .requestCache(cache -> cache.disable())
                .logout(logout -> logout.logoutUrl("/api/platform/logout")
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
                .formLogin(login -> login.loginProcessingUrl(PLATFORM_LOGIN)
                        .successHandler(limit.clearOnSuccess((request, response, authentication) -> response.setStatus(HttpServletResponse.SC_NO_CONTENT)))
                        .failureHandler((request, response, exception) -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .addFilterBefore(limit, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    /** 优先级 2：顾客端安全链（{@code /api/customer/**}），挂载 {@link CustomerAccessFilter} 实时校验顾客会话版本。 */
    @Bean
    @Order(2)
    SecurityFilterChain customerSecurity(HttpSecurity http, ObjectProvider<CustomerAccounts> customers,
                                         PasswordEncoder passwords, ObjectProvider<RedisLoginAttempts> attempts,
                                         SessionAuthenticationStrategy customerSessionAuthenticationStrategy) throws Exception {
        var paths = PathPatternRequestMatcher.withDefaults();
        var limit = new LoginLimitFilter(attempts, CUSTOMER_LOGIN, "customer");
        var provider = new DaoAuthenticationProvider(username -> {
            var accounts = customers.getIfAvailable();
            if (accounts == null) throw new UsernameNotFoundException("顾客账号不存在");
            return accounts.loadUserByUsername(username);
        });
        provider.setPasswordEncoder(passwords);
        var scope = SessionScope.CUSTOMER;
        return http.securityMatcher(paths.matcher("/api/customer/**"))
                .authenticationManager(new ProviderManager(provider))
                .securityContext(context -> context.securityContextRepository(scope.context()))
                .csrf(csrf -> csrf.csrfTokenRepository(scope.csrf()))
                .sessionManagement(session -> session.sessionAuthenticationStrategy(customerSessionAuthenticationStrategy))
                .authorizeHttpRequests(auth -> auth.requestMatchers(CustomerAccessFilter.CSRF, CustomerAccessFilter.REGISTER).permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET, "/api/customer/auth/captcha").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.POST,
                                "/api/customer/auth/email/send", "/api/customer/auth/email/verify").permitAll()
                        .anyRequest().hasRole("CUSTOMER"))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .requestCache(cache -> cache.disable())
                .logout(logout -> logout.logoutUrl("/api/customer/logout").invalidateHttpSession(false)
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
                .formLogin(login -> login.loginProcessingUrl(CUSTOMER_LOGIN)
                        .successHandler(limit.clearOnSuccess((request, response, authentication) -> response.setStatus(HttpServletResponse.SC_NO_CONTENT)))
                        .failureHandler((request, response, exception) -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .addFilterBefore(limit, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new CustomerAccessFilter(customers), AuthorizationFilter.class)
                .build();
    }

    @Bean
    SessionAuthenticationStrategy customerSessionAuthenticationStrategy() {
        return new CompositeSessionAuthenticationStrategy(java.util.List.of(
                new ChangeSessionIdAuthenticationStrategy(),
                new CsrfAuthenticationStrategy(SessionScope.CUSTOMER.csrf())));
    }

    @Bean
    PublicOrderLimit.LookupFailures publicOrderLookupFailures() {
        return new PublicOrderLimit.LookupFailures();
    }

    @Bean
    @Order(3)
    SecurityFilterChain digitalPublicSecurity(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/public/**")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable()).requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterBefore(new PublicOrderLimit(), AuthorizationFilter.class).build();
    }

    /** 商家端与公共资源兜底安全链。 */
    @Bean
    @Order(4)
    SecurityFilterChain merchantSecurity(HttpSecurity http, AccountCredentialsRepository accounts,
                                         PasswordEncoder passwords, UserDetailsService merchantUsers,
                                         ObjectProvider<RedisLoginAttempts> attempts) throws Exception {
        var limit = new LoginLimitFilter(attempts, MERCHANT_LOGIN, "merchant");
        var success = new SavedRequestAwareAuthenticationSuccessHandler();
        success.setDefaultTargetUrl(MERCHANT_PAGE);
        success.setAlwaysUseDefaultTargetUrl(true);
        return scoped(http, SessionScope.MERCHANT, accounts, passwords, merchantUsers)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(MERCHANT_API).hasRole(MERCHANT)
                        .anyRequest().permitAll())
                .exceptionHandling(errors -> errors.defaultAuthenticationEntryPointFor(
                        new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), MERCHANT_API))
                .logout(logout -> logout.logoutSuccessUrl(MERCHANT_PAGE + "?logout"))
                .formLogin(login -> login.loginPage(MERCHANT_PAGE)
                        .loginProcessingUrl(MERCHANT_LOGIN)
                        .successHandler(limit.clearOnSuccess(success))
                        .failureUrl(MERCHANT_PAGE + "?error")
                        .permitAll())
                .addFilterBefore(limit, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    /** 为平台端与商家端注入统一的独立会话作用域、CSRF 仓储、防会话固定策略与实时状态复核过滤器。 */
    private HttpSecurity scoped(HttpSecurity http, SessionScope scope, AccountCredentialsRepository accounts,
                                PasswordEncoder passwords, UserDetailsService users) throws Exception {
        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(passwords);
        return http
                .authenticationManager(new ProviderManager(provider))
                .securityContext(context -> context.securityContextRepository(scope.context()))
                .csrf(csrf -> csrf.csrfTokenRepository(scope.csrf()))
                .sessionManagement(session -> session.sessionFixation(fixation -> fixation.changeSessionId()))
                .logout(logout -> logout.invalidateHttpSession(false))
                .addFilterAfter(new AccountAccessFilter(accounts, scope), AuthorizationFilter.class);
    }

    @Bean
    UserDetailsService merchantUsers(AccountCredentialsRepository accounts) {
        return accountUsers(accounts, MERCHANT);
    }

    /** 按指定角色构建账号加载服务，防止平台管理员与商家账号跨端混登。 */
    private static UserDetailsService accountUsers(AccountCredentialsRepository accounts, String role) {
        return username -> accounts.findCredentials(username)
                .filter(account -> role.equals(account.access().role()))
                .map(account -> new AccountPrincipal(account.access(), account.passwordHash()))
                .orElseThrow(() -> new UsernameNotFoundException("登录账号不存在"));
    }

    /**
     * 包装 Spring 委派密码编码器，强制校验明文密码的 UTF-8 字节长度不超过 72 字节（BCrypt 截断边界），
     * 避免超长密码被静默截断或引发底层异常。
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        var delegate = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        return new PasswordEncoder() {
            @Override
            public String encode(CharSequence password) {
                if (!fitsPasswordEncoding(password)) throw new IllegalArgumentException("密码超出编码长度限制");
                return delegate.encode(password);
            }

            @Override
            public boolean matches(CharSequence password, String encodedPassword) {
                return fitsPasswordEncoding(password) && delegate.matches(password, encodedPassword);
            }

            @Override
            public boolean upgradeEncoding(String encodedPassword) {
                return delegate.upgradeEncoding(encodedPassword);
            }
        };
    }

    /** 校验密码非空且字符数及 UTF-8 编码字节数均未超出 72 字节上限。 */
    static boolean fitsPasswordEncoding(CharSequence password) {
        return password != null && password.length() <= PASSWORD_MAX_BYTES
                && password.toString().getBytes(StandardCharsets.UTF_8).length <= PASSWORD_MAX_BYTES;
    }
}
