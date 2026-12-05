package com.commerceai.order;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.context.annotation.Import;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import com.jayway.jsonpath.JsonPath;
import org.springframework.mock.web.MockHttpSession;
import jakarta.servlet.http.Cookie;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.http.MediaType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles({"demo", "test", "redis-session"})
@Import(CustomerOtpMySqlTest.CaptureConfiguration.class)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}",
        "spring.data.redis.host=${XINGHE_REDIS_HOST:127.0.0.1}",
        "spring.data.redis.port=${XINGHE_REDIS_PORT:6379}",
        "xinghe.mail.otp.provider=stub"
})
@AutoConfigureMockMvc(print = org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint.NONE)
class CustomerOtpMySqlTest {
    @Autowired private CustomerEmailOtpService otp;
    @Autowired private CustomerCaptchaService captcha;
    @Autowired private CustomerAccounts accounts;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CapturingSender sender;
    @Autowired private MockMvc mvc;

    @BeforeEach void reset() { sender.lastCode.set(null); }

    @Test
    void otpIsPurposeAndEmailBoundAndCanOnlyBeConsumedOnce() {
        String email = email();
        var picture = captcha.issue("127.0.0.1");
        String answer = jdbc.queryForObject("SELECT code_hmac FROM customer_captcha WHERE id=?", String.class, picture.challengeId());
        // A bad captcha answer is consumed even though its caller receives failure.
        assertThat(captcha.consume(picture.challengeId(), "wrong-answer", "127.0.0.1")).isFalse();
        assertThat(jdbc.queryForObject("SELECT consumed_at IS NOT NULL FROM customer_captcha WHERE id=?", Boolean.class, picture.challengeId())).isTrue();
        assertThat(answer).hasSize(64);

        var usable = captcha.issueForTest("127.0.0.1");
        var sent = otp.send(email, "login", usable.challengeId(), usable.answer(), "127.0.0.1", null, null);
        String code = sender.lastCode.get();
        assertThat(code).matches("[0-9]{6}");
        assertThat(sent.challengeId()).isNotBlank();
        assertThat(otp.consume(sent.challengeId(), email, "bind", code, null, null, "127.0.0.1")).isFalse();
        assertThat(otp.consume(sent.challengeId(), email, "login", code, null, null, "127.0.0.1")).isTrue();
        assertThat(otp.consume(sent.challengeId(), email, "login", code, null, null, "127.0.0.1")).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM customer_email_otp WHERE id=?", String.class, sent.challengeId())).isEqualTo("consumed");
    }

    @Test
    void verifiedEmailCanCreateAnIndependentRandomPasswordCustomer() {
        String email = email();
        assertThat(accounts.loadCustomerByEmail(email)).isNull();
        var created = accounts.createEmailCustomer(email);
        assertThat(created.isEnabled()).isTrue();
        assertThat(accounts.email(created.getUsername())).isEqualTo(email);
        assertThat(jdbc.queryForObject("SELECT password_hash FROM customer_account WHERE email=?", String.class, email))
                .startsWith("{bcrypt}");
    }

    @Test
    void parallelFirstSendForSameEmailReservesOnlyOneQuotaRow() throws Exception {
        String email = email();
        var c1 = captcha.issueForTest("127.0.0.2"); var c2 = captcha.issueForTest("127.0.0.3");
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { sendAfter(ready, start, email, c1.challengeId(), c1.answer(), "127.0.0.2"); return null; });
            var second = pool.submit(() -> { sendAfter(ready, start, email, c2.challengeId(), c2.answer(), "127.0.0.3"); return null; });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue(); start.countDown();
            int success = 0, limited = 0;
            for (var f : java.util.List.of(first, second)) {
                try { f.get(15, TimeUnit.SECONDS); success++; }
                catch (java.util.concurrent.ExecutionException e) {
                    if (e.getCause() instanceof ResponseStatusException response && response.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS) limited++;
                    else throw e;
                }
            }
            assertThat(success).isEqualTo(1); assertThat(limited).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("SELECT day_count FROM customer_email_quota WHERE email=?", Integer.class, email)).isEqualTo(1);
    }

    @Test
    void fifthWrongCodeLocksChallengeAndAConcurrentCorrectCodeCannotRecoverIt() {
        String email = email(); var c = captcha.issueForTest("127.0.0.4");
        var sent = otp.send(email, "login", c.challengeId(), c.answer(), "127.0.0.4", null, null);
        String wrong = "000000".equals(sender.lastCode.get()) ? "000001" : "000000";
        for (int i = 0; i < 5; i++) assertThat(otp.consume(sent.challengeId(), email, "login", wrong, null, null, "127.0.0.4")).isFalse();
        assertThat(otp.consume(sent.challengeId(), email, "login", sender.lastCode.get(), null, null, "127.0.0.4")).isFalse();
        assertThat(jdbc.queryForObject("SELECT attempts FROM customer_email_otp WHERE id=?", Integer.class, sent.challengeId())).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT status FROM customer_email_otp WHERE id=?", String.class, sent.challengeId())).isEqualTo("locked");
    }

    @Test
    void emailLoginRunsThroughCustomerChainAndRotatesSessionAndCsrf() throws Exception {
        String email = email();
        var csrfResult = mvc.perform(get("/api/customer/csrf").session(new MockHttpSession())).andReturn();
        String csrfHeader = JsonPath.read(csrfResult.getResponse().getContentAsString(), "$.csrfHeader");
        String oldToken = JsonPath.read(csrfResult.getResponse().getContentAsString(), "$.csrfToken");
        Cookie oldSession = csrfResult.getResponse().getCookie("SESSION");
        assertThat(oldSession).isNotNull();
        String oldId = oldSession.getValue();
        var challenge = captcha.issueForTest("127.0.0.1");
        var captchaResponse = mvc.perform(get("/api/customer/auth/captcha").cookie(oldSession)).andReturn();
        assertThat(captchaResponse.getResponse().getStatus()).isEqualTo(200);
        String captchaId = challenge.challengeId();
        String answer = challenge.answer();
        var send = mvc.perform(post("/api/customer/auth/email/send").cookie(oldSession).header(csrfHeader, oldToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"captchaId\":\"" + captchaId + "\",\"captchaAnswer\":\"" + answer + "\"}"))
                .andReturn();
        assertThat(send.getResponse().getStatus()).isEqualTo(200);
        String otpChallenge = JsonPath.read(send.getResponse().getContentAsString(), "$.challengeId");
        String code = sender.lastCode.get();
        var verify = mvc.perform(post("/api/customer/auth/email/verify").cookie(oldSession).header(csrfHeader, oldToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"challengeId\":\"" + otpChallenge + "\",\"code\":\"" + code + "\"}"))
                .andReturn();
        assertThat(verify.getResponse().getStatus()).withFailMessage("OTP verify response status=%s handler=%s exception=%s otpStatus=%s accountCount=%s",
                verify.getResponse().getStatus(), verify.getHandler(), verify.getResolvedException(),
                jdbc.queryForObject("SELECT status FROM customer_email_otp WHERE id=?", String.class, otpChallenge),
                jdbc.queryForObject("SELECT COUNT(*) FROM customer_account WHERE email=?", Integer.class, email)).isEqualTo(200);
        Cookie rotatedSession = verify.getResponse().getCookie("SESSION");
        assertThat(rotatedSession).isNotNull();
        assertThat(rotatedSession.getValue()).isNotEqualTo(oldId);
        String newToken = JsonPath.read(verify.getResponse().getContentAsString(), "$.csrfToken");
        assertThat(newToken).isNotEqualTo(oldToken);
        mvc.perform(post("/api/customer/digital-orders/claim").cookie(oldSession).header(csrfHeader, oldToken)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"orderNumber\":\"invalid\",\"guestQueryToken\":\"invalid\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        mvc.perform(get("/api/customer/session").cookie(rotatedSession))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.email").value(email));
    }

    @Test
    void protectedBindingRechecksPasswordAndStoresOnlyAfterOtpVerification() throws Exception {
        String username = "u_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String password = "Synthetic-Pass-42";
        accounts.register(username, "Synthetic buyer", password);
        var csrfResult = mvc.perform(get("/api/customer/csrf").session(new MockHttpSession())).andReturn();
        Cookie session = csrfResult.getResponse().getCookie("SESSION");
        String csrfHeader = JsonPath.read(csrfResult.getResponse().getContentAsString(), "$.csrfHeader");
        String csrfToken = JsonPath.read(csrfResult.getResponse().getContentAsString(), "$.csrfToken");
        var login = mvc.perform(post("/api/customer/login").cookie(session).header(csrfHeader, csrfToken)
                        .param("username", username).param("password", password)).andReturn();
        assertThat(login.getResponse().getStatus()).isEqualTo(204);
        session = login.getResponse().getCookie("SESSION");
        assertThat(session).isNotNull();
        var rotatedCsrf = mvc.perform(get("/api/customer/csrf").cookie(session)).andReturn();
        csrfHeader = JsonPath.read(rotatedCsrf.getResponse().getContentAsString(), "$.csrfHeader");
        csrfToken = JsonPath.read(rotatedCsrf.getResponse().getContentAsString(), "$.csrfToken");
        String customerId = accounts.loadUserByUsername(username).getUsername();

        var anonymousCsrf = mvc.perform(get("/api/customer/csrf").session(new MockHttpSession())).andReturn();
        var anonymous = anonymousCsrf.getResponse().getCookie("SESSION");
        String anonymousHeader = JsonPath.read(anonymousCsrf.getResponse().getContentAsString(), "$.csrfHeader");
        String anonymousToken = JsonPath.read(anonymousCsrf.getResponse().getContentAsString(), "$.csrfToken");
        var unauthenticated = mvc.perform(post("/api/customer/email/bind/send").cookie(anonymous).header(anonymousHeader, anonymousToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bound@example.test\",\"currentPassword\":\"" + password + "\",\"captchaId\":\"x\",\"captchaAnswer\":\"x\"}"))
                .andReturn();
        assertThat(unauthenticated.getResponse().getStatus()).isEqualTo(401);

        var wrongPassword = mvc.perform(post("/api/customer/email/bind/send").cookie(session).header(csrfHeader, csrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bound@example.test\",\"currentPassword\":\"wrong\",\"captchaId\":\"x\",\"captchaAnswer\":\"x\"}"))
                .andReturn();
        assertThat(wrongPassword.getResponse().getStatus()).isEqualTo(400);

        var challenge = captcha.issueForTest("127.0.0.1");
        String email = "bound-" + UUID.randomUUID() + "@example.test";
        var sent = mvc.perform(post("/api/customer/email/bind/send").cookie(session).header(csrfHeader, csrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"currentPassword\":\"" + password
                                + "\",\"captchaId\":\"" + challenge.challengeId() + "\",\"captchaAnswer\":\"" + challenge.answer() + "\"}"))
                .andReturn();
        assertThat(sent.getResponse().getStatus()).isEqualTo(200);
        String otpChallenge = JsonPath.read(sent.getResponse().getContentAsString(), "$.challengeId");
        var verified = mvc.perform(post("/api/customer/email/bind/verify").cookie(session).header(csrfHeader, csrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"challengeId\":\"" + otpChallenge
                                + "\",\"code\":\"" + sender.lastCode.get() + "\"}"))
                .andReturn();
        assertThat(verified.getResponse().getStatus()).isEqualTo(200);
        assertThat(accounts.email(customerId)).isEqualTo(email);
    }

    private void sendAfter(CountDownLatch ready, CountDownLatch start, String email, String captchaId, String answer, String ip) throws Exception {
        ready.countDown(); start.await(); otp.send(email, "login", captchaId, answer, ip, null, null);
    }

    private static String email() { return "otp-" + UUID.randomUUID() + "@example.test"; }

    @TestConfiguration
    static class CaptureConfiguration {
        @Bean @Primary CapturingSender captureSender() { return new CapturingSender(); }
    }
    static class CapturingSender implements CustomerEmailOtpSender {
        final AtomicReference<String> lastCode = new AtomicReference<>();
        @Override public void send(String recipient, String code) { lastCode.set(code); }
    }
}
