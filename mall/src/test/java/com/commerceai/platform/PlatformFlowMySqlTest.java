package com.commerceai.platform;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles("demo")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}",
        "XINGHE_PLATFORM_ADMIN_USERNAME=platform-test-owner",
        "XINGHE_PLATFORM_ADMIN_PASSWORD=local-test-admin-password"
})
@AutoConfigureMockMvc
@Transactional
class PlatformFlowMySqlTest {
    private static final String SHOPS = "/api/platform/shops";
    private static final String ACCOUNTS = "/api/platform/accounts";
    private static final String CUSTOMERS = "/api/platform/customers";
    private static final String CUSTOMER_CSRF = "/api/customer/csrf";
    private static final String CUSTOMER_SESSION = "/api/customer/session";
    private static final String PLATFORM_LOGIN = "/api/platform/login";
    private static final String PLATFORM_LOGOUT = "/api/platform/logout";
    private static final String PLATFORM_CSRF = "/api/platform/csrf";
    private static final String MERCHANT_CSRF = "/api/session/csrf";
    private static final String CATALOG = "/api/shops/{shop}/products";
    private static final String PRODUCTS = "/api/merchant/products";
    private static final String PASSWORD = "/api/merchant/session/password";
    private static final String ADMIN = "platform-test-owner";
    private static final String ADMIN_PASSWORD = "local-test-admin-password";
    private static final String NEW_PASSWORD = "third-merchant-local-password";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired @Qualifier("platformBootstrap") private ApplicationRunner bootstrap;

    @Test
    void opensThirdShopAndEnforcesVisibilityAndCredentialsAcrossAllThreeEnds() throws Exception {
        var admin = platformLogin(new MockHttpSession());
        String shop = newShopId();
        String account = "merchant-" + shop;
        String temporary = open(admin, shop, account);

        mvc.perform(get(CATALOG, shop)).andExpect(status().isOk())
                .andExpect(jsonPath("$.products").isEmpty());
        mvc.perform(get(SHOPS + "/{id}", shop).session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts[0].username").value(account))
                .andExpect(jsonPath("$.temporaryPassword").doesNotExist())
                .andExpect(jsonPath("$.accounts[0].passwordHash").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT password_hash FROM platform_account WHERE username = ?", String.class, account))
                .isNotEqualTo(temporary);

        var first = login(account, temporary);
        mvc.perform(get("/api/merchant/session").session(first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(shop))
                .andExpect(jsonPath("$.mustChangePassword").value(true));
        mvc.perform(get(PRODUCTS).session(first)).andExpect(status().isForbidden());
        mvc.perform(post(PASSWORD).session(first).contentType(MediaType.APPLICATION_JSON).content(password(NEW_PASSWORD)))
                .andExpect(status().isForbidden());
        mvc.perform(post(PASSWORD).session(first).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(password(NEW_PASSWORD)))
                .andExpect(status().isNoContent());
        rejectLogin(account, temporary);

        var merchant = login(account, NEW_PASSWORD);
        var stillOpen = login(account, NEW_PASSWORD);
        var result = mvc.perform(post(PRODUCTS).session(merchant).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"联调测试商品","price":"19.90","stock":8,"published":false}
                                """))
                .andExpect(status().isCreated()).andReturn();
        String product = value(result, "$.id");
        mvc.perform(get(CATALOG + "/{product}", shop, product)).andExpect(status().isNotFound());
        mvc.perform(put(PRODUCTS + "/{product}/publication", product).session(merchant).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"published\":true}"))
                .andExpect(status().isNoContent());
        mvc.perform(get(CATALOG + "/{product}", shop, product)).andExpect(status().isOk());
        mvc.perform(get(CATALOG + "/{product}", "a", product)).andExpect(status().isNotFound());

        mvc.perform(put(SHOPS + "/{id}/name", shop).session(admin).with(platformCsrf(admin))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"联调改名\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(shop));
        mvc.perform(get("/api/merchant/session").session(merchant)).andExpect(status().isOk())
                .andExpect(jsonPath("$.shopName").value("联调改名"));
        mvc.perform(get(CATALOG, shop)).andExpect(status().isOk()).andExpect(jsonPath("$.shopName").value("联调改名"));

        accountStatus(admin, account, "disabled");
        rejectLogin(account, NEW_PASSWORD);
        mvc.perform(get(PRODUCTS).session(merchant)).andExpect(status().isUnauthorized());
        mvc.perform(get(CATALOG, shop)).andExpect(status().isOk()).andExpect(jsonPath("$.products[0].id").value(product));
        accountStatus(admin, account, "enabled");
        mvc.perform(get(PRODUCTS).session(stillOpen)).andExpect(status().isUnauthorized());

        var beforeShopStop = login(account, NEW_PASSWORD);
        var evenAfterRestore = login(account, NEW_PASSWORD);
        mvc.perform(put(SHOPS + "/{id}/status", shop).session(admin).with(platformCsrf(admin))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"disabled\",\"reason\":\"  \"}"))
                .andExpect(status().isBadRequest());
        shopStatus(admin, shop, "disabled", "测试整改")
                .andExpect(jsonPath("$.lastChange.operator").value(ADMIN))
                .andExpect(jsonPath("$.lastChange.reason").value("测试整改"))
                .andExpect(jsonPath("$.lastChange.at").isNotEmpty());
        mvc.perform(get(PRODUCTS).session(beforeShopStop)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/shops")).andExpect(jsonPath("$[*].id", not(hasItem(shop))));
        mvc.perform(get(CATALOG + "/{product}", shop, product)).andExpect(status().isNotFound());
        rejectLogin(account, NEW_PASSWORD);

        shopStatus(admin, shop, "enabled", "");
        mvc.perform(get(PRODUCTS).session(evenAfterRestore)).andExpect(status().isUnauthorized());
        mvc.perform(get(CATALOG + "/{product}", shop, product)).andExpect(status().isOk());
        accountStatus(admin, account, "disabled");
        shopStatus(admin, shop, "disabled", "验证恢复后账号状态");
        shopStatus(admin, shop, "enabled", "");
        rejectLogin(account, NEW_PASSWORD);
        accountStatus(admin, account, "enabled");

        var beforeReset = login(account, NEW_PASSWORD);
        result = mvc.perform(post(ACCOUNTS + "/{username}/password-reset", account).session(admin).with(platformCsrf(admin)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        String replacement = value(result, "$.temporaryPassword");
        assertThat(replacement).isNotBlank().isNotEqualTo(temporary);
        mvc.perform(get(PRODUCTS).session(beforeReset)).andExpect(status().isUnauthorized());
        rejectLogin(account, NEW_PASSWORD);
        mvc.perform(get("/api/merchant/session").session(login(account, replacement))).andExpect(status().isOk())
                .andExpect(jsonPath("$.mustChangePassword").value(true));
        mvc.perform(get(ACCOUNTS).param("q", account).session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].temporaryPassword").doesNotExist());
        assertThat(jdbc.queryForList("SELECT operation FROM platform_audit WHERE target = ? AND operator = ? ORDER BY id",
                String.class, shop, ADMIN)).contains("shop_opened", "shop_disabled", "shop_restored");
        assertThat(jdbc.queryForList("SELECT operation FROM platform_audit WHERE target = ? AND operator = ? ORDER BY id",
                String.class, account, ADMIN)).contains("account_disabled", "account_restored", "password_reset");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void platformWritesNeedTheRightRoleAndCsrfAndDuplicatesRollBack() throws Exception {
        var admin = platformLogin(new MockHttpSession());
        var merchant = login("merchant-a", "demo-a");
        String id = newShopId();
        String proposedAccount = "merchant-" + id;
        mvc.perform(get(SHOPS)).andExpect(status().isUnauthorized());
        mvc.perform(get(SHOPS).session(merchant)).andExpect(status().isUnauthorized());
        mvc.perform(get(PRODUCTS).session(admin)).andExpect(status().isUnauthorized());
        mvc.perform(post(SHOPS).session(admin).contentType(MediaType.APPLICATION_JSON).content(shopBody(id, proposedAccount)))
                .andExpect(status().isForbidden());
        mvc.perform(post(SHOPS).session(admin).with(platformCsrf(admin))
                        .contentType(MediaType.APPLICATION_JSON).content(shopBody(id, "merchant-a")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.fieldErrors.username").isNotEmpty());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM platform_shop WHERE id = ?", Long.class, id)).isZero();
        mvc.perform(post(SHOPS).session(admin).with(platformCsrf(admin))
                        .contentType(MediaType.APPLICATION_JSON).content(shopBody("a", proposedAccount)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.fieldErrors.id").isNotEmpty());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM platform_account WHERE username = ?", Long.class, proposedAccount)).isZero();
        mvc.perform(get(SHOPS).param("q", "青屿").param("status", "enabled").session(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$[*].id", hasItem("a")));
    }

    @Test
    void keepsBothRolesSignedInAndLogsOutOnlyTheRequestedRole() throws Exception {
        var browser = platformLogin(new MockHttpSession());
        loginMerchant(browser, "merchant-a", "demo-a");
        mvc.perform(get("/api/platform/session").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(ADMIN));
        mvc.perform(get("/api/merchant/session").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value("a"));

        mvc.perform(post(PLATFORM_LOGOUT).session(browser).with(csrfHeader(MERCHANT_CSRF, browser)))
                .andExpect(status().isForbidden());
        mvc.perform(post(PLATFORM_LOGOUT).session(browser).with(platformCsrf(browser)))
                .andExpect(status().isNoContent());
        mvc.perform(get(SHOPS).session(browser)).andExpect(status().isUnauthorized());
        mvc.perform(get(PRODUCTS).session(browser)).andExpect(status().isOk());

        platformLogin(browser);
        mvc.perform(post("/logout").session(browser).with(csrfHeader(MERCHANT_CSRF, browser)))
                .andExpect(redirectedUrl("/live.html?logout"));
        mvc.perform(get(PRODUCTS).session(browser)).andExpect(status().isUnauthorized());
        mvc.perform(get(SHOPS).session(browser)).andExpect(status().isOk());

        var otherBrowser = new MockHttpSession();
        mvc.perform(post(PLATFORM_LOGIN).session(otherBrowser).with(platformCsrf(otherBrowser))
                        .param("username", "merchant-a").param("password", "demo-a"))
                .andExpect(status().isUnauthorized());
        rejectLogin(ADMIN, ADMIN_PASSWORD);
    }

    @Test
    void administersCustomerAccountsWithoutRevivingOldSessionsOrChangingOtherRoles() throws Exception {
        var browser = platformLogin(new MockHttpSession());
        var customerOnly = new MockHttpSession();
        String suffix = UUID.randomUUID().toString().substring(0, 10);
        String username = "buyer-" + suffix;
        String nickname = "联调顾客" + suffix;
        String original = "customer-test-original";
        mvc.perform(post("/api/customer/register").session(browser).with(csrfHeader(CUSTOMER_CSRF, browser))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","nickname":"%s","password":"%s"}
                                """.formatted(username, nickname, original)))
                .andExpect(status().isCreated());
        customerLogin(browser, username, original).andExpect(status().isNoContent());
        customerLogin(customerOnly, username, original).andExpect(status().isNoContent());

        mvc.perform(get(CUSTOMERS).session(customerOnly)).andExpect(status().isUnauthorized());
        mvc.perform(get(CUSTOMERS).session(login("merchant-a", "demo-a"))).andExpect(status().isUnauthorized());
        var listed = mvc.perform(get(CUSTOMERS).session(browser).param("q", nickname).param("status", "enabled"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.accounts.length()").value(1))
                .andExpect(jsonPath("$.accounts[0].username").value(username))
                .andExpect(jsonPath("$.accounts[0].status").value("enabled"))
                .andExpect(jsonPath("$.accounts[0].passwordHash").doesNotExist()).andReturn();
        String id = value(listed, "$.accounts[0].id");
        String statusPath = CUSTOMERS + "/{id}/status";
        String resetPath = CUSTOMERS + "/{id}/password-reset";
        mvc.perform(put(statusPath, id).session(browser).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"disabled\"}")).andExpect(status().isForbidden());
        mvc.perform(post(resetPath, id).session(customerOnly).with(platformCsrf(customerOnly)))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(statusPath, id).session(browser).with(platformCsrf(browser))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"disabled\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("disabled"));
        mvc.perform(get("/api/customer/orders").session(browser)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/platform/session").session(browser)).andExpect(status().isOk());
        customerLogin(new MockHttpSession(), username, original).andExpect(status().isUnauthorized());
        mvc.perform(get(CUSTOMERS).session(browser).param("q", username.toUpperCase(java.util.Locale.ROOT)).param("status", "disabled"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accounts[0].id").value(id));

        mvc.perform(put(statusPath, id).session(browser).with(platformCsrf(browser))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"enabled\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("enabled"));
        mvc.perform(get(CUSTOMER_SESSION).session(customerOnly)).andExpect(status().isUnauthorized());
        customerLogin(browser, username, original).andExpect(status().isNoContent());
        var result = mvc.perform(post(resetPath, id).session(browser).with(platformCsrf(browser)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        String replacement = value(result, "$.newPassword");
        assertThat(replacement).isNotBlank().isNotEqualTo(original);
        mvc.perform(get(CUSTOMER_SESSION).session(browser)).andExpect(status().isUnauthorized());
        customerLogin(browser, username, original).andExpect(status().isUnauthorized());
        customerLogin(browser, username, replacement).andExpect(status().isNoContent());
        mvc.perform(get(CUSTOMER_SESSION).session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value(nickname));
        assertThat(jdbc.queryForObject("SELECT id FROM customer_account WHERE username = ?", String.class, username)).isEqualTo(id);
        assertThat(jdbc.queryForList("SELECT operation FROM platform_audit WHERE target = ? ORDER BY id", String.class, username))
                .containsExactly("customer_disabled", "customer_restored", "customer_password_reset");
    }

    @Test
    void changesRegularMerchantPasswordWithoutSigningOutTheAdministrator() throws Exception {
        var browser = platformLogin(new MockHttpSession());
        String shop = newShopId();
        String account = "merchant-" + shop;
        String temporary = open(browser, shop, account);
        var firstLogin = login(account, temporary);
        mvc.perform(post(PASSWORD).session(firstLogin).with(csrfHeader(MERCHANT_CSRF, firstLogin))
                        .contentType(MediaType.APPLICATION_JSON).content(password(NEW_PASSWORD)))
                .andExpect(status().isNoContent());

        String replacement = "regular-merchant-new-password";
        loginMerchant(browser, account, NEW_PASSWORD);
        var olderLogin = login(account, NEW_PASSWORD);
        mvc.perform(post(PASSWORD).session(browser).contentType(MediaType.APPLICATION_JSON)
                        .content(password(replacement, NEW_PASSWORD)))
                .andExpect(status().isForbidden());
        mvc.perform(post(PASSWORD).session(browser).with(csrfHeader(MERCHANT_CSRF, browser))
                        .contentType(MediaType.APPLICATION_JSON).content(password(replacement)))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PASSWORD).session(browser).with(csrfHeader(MERCHANT_CSRF, browser))
                        .contentType(MediaType.APPLICATION_JSON).content(password(replacement, "incorrect-password")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PASSWORD).session(browser).with(csrfHeader(MERCHANT_CSRF, browser))
                        .contentType(MediaType.APPLICATION_JSON).content(password(NEW_PASSWORD, NEW_PASSWORD)))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PRODUCTS).session(olderLogin)).andExpect(status().isOk());

        mvc.perform(post(PASSWORD).session(browser).with(csrfHeader(MERCHANT_CSRF, browser))
                        .contentType(MediaType.APPLICATION_JSON).content(password(replacement, NEW_PASSWORD)))
                .andExpect(status().isNoContent()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(PRODUCTS).session(browser)).andExpect(status().isUnauthorized());
        mvc.perform(get(PRODUCTS).session(olderLogin)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/platform/session").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(ADMIN));
        rejectLogin(account, NEW_PASSWORD);
        mvc.perform(get("/api/merchant/session").session(login(account, replacement))).andExpect(status().isOk())
                .andExpect(jsonPath("$.mustChangePassword").value(false));
    }

    @Test
    void rerunningBootstrapPreservesPriorShopAndAccountChanges() throws Exception {
        jdbc.update("UPDATE platform_shop SET name = ?, enabled = FALSE WHERE id = 'a'", "运营已改名");
        jdbc.update("UPDATE platform_account SET enabled = FALSE, session_version = 3 WHERE username = 'merchant-a'");
        bootstrap.run(new DefaultApplicationArguments());
        bootstrap.run(new DefaultApplicationArguments());

        assertThat(jdbc.queryForObject("SELECT name FROM platform_shop WHERE id = 'a'", String.class)).isEqualTo("运营已改名");
        assertThat(jdbc.queryForObject("SELECT enabled FROM platform_shop WHERE id = 'a'", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT enabled FROM platform_account WHERE username = 'merchant-a'", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT session_version FROM platform_account WHERE username = 'merchant-a'", Long.class)).isEqualTo(3L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM platform_shop WHERE id IN ('a', 'b')", Long.class)).isEqualTo(2L);
    }

    private MockHttpSession login(String username, String password) throws Exception {
        return (MockHttpSession) mvc.perform(post("/login").with(csrf()).param("username", username).param("password", password))
                .andExpect(redirectedUrl("/live.html")).andReturn().getRequest().getSession(false);
    }

    private void loginMerchant(MockHttpSession browser, String username, String password) throws Exception {
        mvc.perform(post("/login").session(browser).with(csrfHeader(MERCHANT_CSRF, browser))
                        .param("username", username).param("password", password))
                .andExpect(redirectedUrl("/live.html"));
    }

    private MockHttpSession platformLogin(MockHttpSession session) throws Exception {
        return (MockHttpSession) mvc.perform(post(PLATFORM_LOGIN).session(session).with(platformCsrf(session))
                        .param("username", ADMIN).param("password", ADMIN_PASSWORD))
                .andExpect(status().isNoContent()).andReturn().getRequest().getSession(false);
    }

    private ResultActions customerLogin(MockHttpSession session, String username, String password) throws Exception {
        return mvc.perform(post("/api/customer/login").session(session).with(csrfHeader(CUSTOMER_CSRF, session))
                .param("username", username).param("password", password));
    }

    private RequestPostProcessor platformCsrf(MockHttpSession session) throws Exception {
        return csrfHeader(PLATFORM_CSRF, session);
    }

    private RequestPostProcessor csrfHeader(String endpoint, MockHttpSession session) throws Exception {
        var result = mvc.perform(get(endpoint).session(session)).andExpect(status().isOk()).andReturn();
        String headerName = value(result, "$.csrfHeader");
        String token = value(result, "$.csrfToken");
        return request -> {
            request.addHeader(headerName, token);
            return request;
        };
    }

    private void rejectLogin(String username, String password) throws Exception {
        mvc.perform(post("/login").with(csrf()).param("username", username).param("password", password))
                .andExpect(redirectedUrl("/live.html?error"));
    }

    private String open(MockHttpSession admin, String shop, String account) throws Exception {
        var result = mvc.perform(post(SHOPS).session(admin).with(platformCsrf(admin))
                        .contentType(MediaType.APPLICATION_JSON).content(shopBody(shop, account)))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.account.username").value(account)).andReturn();
        return value(result, "$.temporaryPassword");
    }

    private void accountStatus(MockHttpSession admin, String account, String next) throws Exception {
        mvc.perform(put(ACCOUNTS + "/{account}/status", account).session(admin).with(platformCsrf(admin))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"%s\"}".formatted(next)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(next));
    }

    private ResultActions shopStatus(MockHttpSession admin, String shop, String next, String reason) throws Exception {
        return mvc.perform(put(SHOPS + "/{shop}/status", shop).session(admin).with(platformCsrf(admin))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"%s\",\"reason\":\"%s\"}".formatted(next, reason)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(next));
    }

    private static String newShopId() { return "shop-" + UUID.randomUUID().toString().substring(0, 12); }

    private static String shopBody(String shop, String account) {
        return "{\"id\":\"%s\",\"name\":\"联调新店\",\"username\":\"%s\"}".formatted(shop, account);
    }

    private static String password(String password) { return "{\"password\":\"%s\"}".formatted(password); }

    private static String password(String password, String currentPassword) {
        return "{\"password\":\"%s\",\"currentPassword\":\"%s\"}".formatted(password, currentPassword);
    }

    private static String value(MvcResult result, String path) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), path);
    }
}
