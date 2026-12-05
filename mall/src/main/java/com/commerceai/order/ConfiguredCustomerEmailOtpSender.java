package com.commerceai.order;

import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;

@Component
final class ConfiguredCustomerEmailOtpSender implements CustomerEmailOtpSender {
    private final String provider;
    private final String from;
    private final JavaMailSender mail;
    private final Environment environment;

    ConfiguredCustomerEmailOtpSender(@Value("${xinghe.mail.otp.provider:disabled}") String provider,
                                     @Value("${xinghe.mail.otp.from:}") String from,
                                     JavaMailSender mail, Environment environment) {
        this.provider = provider; this.from = from; this.mail = mail; this.environment = environment;
    }

    @Override public void send(String recipient, String code) {
        if ("stub".equals(provider)) {
            if (!environment.acceptsProfiles(org.springframework.core.env.Profiles.of("test")))
                throw new IllegalStateException("Email OTP stub is restricted to the test profile");
            return;
        }
        if (!"smtp".equals(provider) || from.isBlank()) throw new IllegalStateException("Email OTP sender is disabled");
        try {
            MimeMessage message = mail.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, StandardCharsets.UTF_8.name());
            helper.setFrom(from); helper.setTo(recipient); helper.setSubject("星河商城登录验证码");
            helper.setText("您的验证码是 " + code + "，5 分钟内有效。请勿向他人透露。", false);
            mail.send(message);
        } catch (Exception ignored) {
            throw new IllegalStateException("Email OTP delivery failed");
        }
    }
}
