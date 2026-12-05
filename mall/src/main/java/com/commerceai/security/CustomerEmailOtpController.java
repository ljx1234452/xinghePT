package com.commerceai.security;

import com.commerceai.order.CustomerAccounts;
import com.commerceai.order.CustomerCaptchaService;
import com.commerceai.order.CustomerEmailOtpService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;

@RestController
public class CustomerEmailOtpController {
    private final CustomerCaptchaService captcha;
    private final CustomerEmailOtpService otp;
    private final CustomerAccounts accounts;
    private final CustomerOtpAuthenticator authenticator;

    public CustomerEmailOtpController(CustomerCaptchaService captcha, CustomerEmailOtpService otp,
                                      CustomerAccounts accounts, CustomerOtpAuthenticator authenticator) {
        this.captcha = captcha; this.otp = otp; this.accounts = accounts; this.authenticator = authenticator;
    }

    @GetMapping("/api/customer/auth/captcha")
    public ResponseEntity<CustomerCaptchaService.Captcha> captcha(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(captcha.issue(request.getRemoteAddr()));
    }

    @PostMapping("/api/customer/auth/email/send")
    public ResponseEntity<CustomerEmailOtpService.SendResult> send(@RequestBody SendRequest form, HttpServletRequest request) {
        var result = otp.send(form.email(), "login", form.captchaId(), form.captchaAnswer(), request.getRemoteAddr(), null, null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping("/api/customer/auth/email/verify")
    public ResponseEntity<LoginSession> verify(@RequestBody VerifyRequest form, HttpServletRequest request,
                                                HttpServletResponse response) {
        if (!otp.consume(form.challengeId(), form.email(), "login", form.code(), null, null, request.getRemoteAddr()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "验证码无效或已过期，请重新获取。");
        var result = authenticator.authenticate(form.email(), request, response);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(session(result));
    }

    @PostMapping("/api/customer/email/bind/send")
    public ResponseEntity<CustomerEmailOtpService.SendResult> bindSend(Principal principal, @RequestBody BindSendRequest form,
                                                                        HttpServletRequest request) {
        String customerId = principal.getName();
        if (accounts.email(customerId) != null) throw new ResponseStatusException(HttpStatus.CONFLICT, "当前账号已绑定邮箱。");
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        long version = accounts.principalVersion(authentication == null ? null : authentication.getPrincipal());
        if (version < 0 || !accounts.verifyCurrentPassword(customerId, version, form.currentPassword()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请核对当前密码。");
        var result = otp.send(form.email(), "bind", form.captchaId(), form.captchaAnswer(), request.getRemoteAddr(), customerId, version);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping("/api/customer/email/bind/verify")
    public ResponseEntity<BoundSession> bindVerify(Principal principal, @RequestBody VerifyRequest form, HttpServletRequest request) {
        String customerId = principal.getName();
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        long version = accounts.principalVersion(authentication == null ? null : authentication.getPrincipal());
        if (version < 0 || !otp.consume(form.challengeId(), form.email(), "bind", form.code(), customerId, version, request.getRemoteAddr()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "验证码无效或已过期，请重新获取。");
        accounts.bindEmail(customerId, version, form.email());
        String email = accounts.email(customerId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new BoundSession(email, mask(email)));
    }

    private static LoginSession session(CustomerOtpAuthenticator.LoginResult result) {
        return new LoginSession(result.nickname(), result.email(), result.maskedEmail(), result.csrfHeader(), result.csrfParameter(), result.csrfToken());
    }
    private static String mask(String email) {
        int at = email.indexOf('@'); return at < 1 ? "***" : email.substring(0,1) + "***" + email.substring(at);
    }
    public record SendRequest(String email, String captchaId, String captchaAnswer) {
        @Override public String toString() { return "SendRequest[protected]"; }
    }
    public record VerifyRequest(String email, String challengeId, String code) {
        @Override public String toString() { return "VerifyRequest[protected]"; }
    }
    public record BindSendRequest(String email, String currentPassword, String captchaId, String captchaAnswer) {
        @Override public String toString() { return "BindSendRequest[protected]"; }
    }
    public record LoginSession(String nickname,String email,String maskedEmail,String csrfHeader,String csrfParameter,String csrfToken) {}
    public record BoundSession(String email,String maskedEmail) {}
}
