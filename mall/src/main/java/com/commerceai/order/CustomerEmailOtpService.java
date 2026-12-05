package com.commerceai.order;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

@Service
public class CustomerEmailOtpService {
    private static final String GLOBAL = "~global-otp-budget~";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final CustomerCaptchaService captcha;
    private final CustomerEmailOtpSender sender;
    private final java.security.SecureRandom random = new java.security.SecureRandom();
    private final ConcurrentHashMap<String, IpWindow> ipWindows = new ConcurrentHashMap<>();

    public CustomerEmailOtpService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                   CustomerCaptchaService captcha, CustomerEmailOtpSender sender,
                                   @org.springframework.beans.factory.annotation.Value("${xinghe.mail.otp.provider:disabled}") String provider,
                                   @org.springframework.beans.factory.annotation.Value("${xinghe.mail.otp.hmac-secret:}") String hmacSecret) {
        this.jdbc = jdbc; this.tx = new TransactionTemplate(manager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.captcha = captcha; this.sender = sender;
        if ("smtp".equalsIgnoreCase(provider) && (hmacSecret == null || hmacSecret.getBytes(StandardCharsets.UTF_8).length < 32))
            throw new IllegalStateException("XINGHE_MAIL_OTP_HMAC_SECRET must contain at least 32 bytes when SMTP is enabled");
    }

    /** Captcha consumption and quota reservation commit before calling the potentially slow mail provider. */
    public SendResult send(String rawEmail, String purpose, String captchaId, String captchaAnswer,
                           String ip, String customerId, Long sessionVersion) {
        String email = normalizeEmail(rawEmail);
        if (!email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请核对邮箱和验证码。");
        if (!("login".equals(purpose) || "bind".equals(purpose))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求无效。");
        if ("bind".equals(purpose) && (customerId == null || sessionVersion == null)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        enforceIp(ip);
        if (!captcha.consume(captchaId, captchaAnswer, ip)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请刷新图形验证码后重试。");
        String id = UUID.randomUUID().toString();
        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        String codeMac = captcha.hmac("otp|" + id + "|" + purpose + "|" + email + "|" + (customerId == null ? "" : customerId)
                + "|" + (sessionVersion == null ? "" : sessionVersion) + "|" + code);
        Boolean reserved;
        try {
            reserved = tx.execute(status -> reserve(id, email, purpose, customerId, sessionVersion, codeMac, safeIp(ip)));
        } catch (ResponseStatusException e) { throw e; }
        catch (Exception e) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "验证码暂时无法发送，请稍后重试。", e); }
        if (!Boolean.TRUE.equals(reserved)) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请稍后再试。");
        try {
            sender.send(email, code);
            tx.executeWithoutResult(status -> jdbc.update("UPDATE customer_email_otp SET status = 'active' WHERE id = ? AND status = 'sending'", id));
            return new SendResult(id, 60);
        } catch (Exception e) {
            tx.executeWithoutResult(status -> jdbc.update("UPDATE customer_email_otp SET status = 'send_failed' WHERE id = ? AND status = 'sending'", id));
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "验证码暂时无法发送，请稍后重试。");
        }
    }

    private Boolean reserve(String id, String email, String purpose, String customerId, Long version, String hmac, String ip) {
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        jdbc.update("INSERT INTO customer_email_quota (email, day_bucket) VALUES (?, ?) ON DUPLICATE KEY UPDATE email=VALUES(email)", GLOBAL, day);
        jdbc.update("INSERT INTO customer_email_quota (email, day_bucket) VALUES (?, ?) ON DUPLICATE KEY UPDATE email=VALUES(email)", email, day);
        var global = jdbc.query("SELECT day_bucket, day_count FROM customer_email_quota WHERE email = ? FOR UPDATE",
                (rs, n) -> new Quota(rs.getString(1), rs.getInt(2)), GLOBAL).getFirst();
        var quota = jdbc.query("SELECT last_sent_at, day_bucket, day_count FROM customer_email_quota WHERE email = ? FOR UPDATE",
                (rs, n) -> new EmailQuota(rs.getTimestamp(1), rs.getString(2), rs.getInt(3)), email).getFirst();
        if (quota.lastSent() != null && quota.lastSent().toInstant().plusSeconds(60).isAfter(Instant.now())) return false;
        int emailCount = quota.bucket().equals(day) ? quota.count() : 0;
        int globalCount = global.bucket().equals(day) ? global.count() : 0;
        if (emailCount >= 10 || globalCount >= 1000) return false;
        jdbc.update("UPDATE customer_email_quota SET day_bucket = ?, day_count = ?, last_sent_at = NOW(6), updated_at = NOW(6) WHERE email = ?",
                day, emailCount + 1, email);
        jdbc.update("UPDATE customer_email_quota SET day_bucket = ?, day_count = ?, updated_at = NOW(6) WHERE email = ?",
                day, globalCount + 1, GLOBAL);
        jdbc.update("UPDATE customer_email_otp SET status = 'superseded' WHERE email = ? AND purpose = ? AND status IN ('sending','active')", email, purpose);
        jdbc.update("INSERT INTO customer_email_otp (id,email,purpose,subject_customer_id,subject_session_version,code_hmac,request_ip,status,expires_at) VALUES (?,?,?,?,?,?,?,'sending',?)",
                id, email, purpose, customerId, version, hmac, ip, Timestamp.from(Instant.now().plusSeconds(300)));
        return true;
    }

    /** A bad attempt is committed before returning false, including the fifth attempt which locks the challenge. */
    public boolean consume(String id, String rawEmail, String purpose, String code, String customerId, Long version, String ip) {
        String email = normalizeEmail(rawEmail);
        if (id == null || code == null || !code.matches("[0-9]{6}")) return false;
        enforceIp(ip);
        return Boolean.TRUE.equals(tx.execute(status -> {
            var rows = jdbc.query("SELECT email,purpose,subject_customer_id,subject_session_version,code_hmac,status,attempts,max_attempts,expires_at FROM customer_email_otp WHERE id = ? FOR UPDATE",
                    (rs, n) -> new OtpRow(rs.getString(1),rs.getString(2),rs.getString(3),rs.getObject(4,Long.class),rs.getString(5),rs.getString(6),rs.getInt(7),rs.getInt(8),rs.getTimestamp(9)), id);
            if (rows.isEmpty()) return false;
            OtpRow row = rows.getFirst();
            if (!"active".equals(row.status()) || !Instant.now().isBefore(row.expires().toInstant()) || row.attempts() >= row.maxAttempts()) return false;
            boolean bound = email.equals(row.email()) && purpose.equals(row.purpose())
                    && java.util.Objects.equals(customerId, row.customerId()) && java.util.Objects.equals(version, row.version());
            boolean mac = MessageDigest.isEqual(row.hmac().getBytes(StandardCharsets.US_ASCII),
                    captcha.hmac("otp|" + id + "|" + purpose + "|" + email + "|" + (customerId == null ? "" : customerId)
                            + "|" + (version == null ? "" : version) + "|" + code).getBytes(StandardCharsets.US_ASCII));
            if (!bound || !mac) {
                int attempts = row.attempts() + 1;
                jdbc.update("UPDATE customer_email_otp SET attempts = ?, status = ? WHERE id = ?",
                        attempts, attempts >= row.maxAttempts() ? "locked" : row.status(), id);
                return false;
            }
            if (customerId != null) {
                var versions = jdbc.query("SELECT COALESCE(a.enabled,TRUE), COALESCE(a.session_version,0), c.email FROM customer_account c LEFT JOIN customer_account_access a ON a.customer_id = c.id WHERE c.id = ? FOR UPDATE",
                        (rs, n) -> new Object[]{rs.getBoolean(1),rs.getLong(2),rs.getString(3)}, customerId);
                if (versions.isEmpty() || !Boolean.TRUE.equals(versions.getFirst()[0]) || ((Number) versions.getFirst()[1]).longValue() != version) {
                    jdbc.update("UPDATE customer_email_otp SET status='revoked' WHERE id=?", id); return false;
                }
                if ("bind".equals(purpose) && versions.getFirst()[2] != null) {
                    jdbc.update("UPDATE customer_email_otp SET status='consumed', consumed_at=NOW(6) WHERE id=?", id);
                    return false;
                }
            }
            jdbc.update("UPDATE customer_email_otp SET status='consumed', consumed_at=NOW(6) WHERE id=?", id);
            return true;
        }));
    }

    @Scheduled(fixedDelayString = "${xinghe.mail.otp.cleanup-ms:60000}")
    public void cleanup() {
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM customer_captcha WHERE id IN (SELECT id FROM (SELECT id FROM customer_captcha WHERE expires_at < NOW(6) OR consumed_at < TIMESTAMPADD(HOUR,-1,NOW(6)) ORDER BY expires_at LIMIT 200) old_rows)");
            jdbc.update("DELETE FROM customer_email_otp WHERE id IN (SELECT id FROM (SELECT id FROM customer_email_otp WHERE expires_at < NOW(6) OR status IN ('consumed','send_failed','superseded','locked','revoked') AND created_at < TIMESTAMPADD(DAY,-1,NOW(6)) ORDER BY expires_at LIMIT 200) old_rows)");
        });
    }

    private void enforceIp(String ip) {
        long now = System.currentTimeMillis();
        if (ipWindows.size() > 10000) ipWindows.entrySet().removeIf(entry -> now - entry.getValue().since > 86_400_000L);
        String key = safeIp(ip);
        if (!ipWindows.containsKey(key) && ipWindows.size() >= 10000)
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后重试。");
        IpWindow window = ipWindows.computeIfAbsent(key, ignored -> new IpWindow(now));
        synchronized (window) {
            if (now - window.since >= 3_600_000L) { window.since = now; window.count.set(0); }
            if (window.count.incrementAndGet() > 20) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后重试。");
        }
    }
    public static String normalizeEmail(String email) { return email == null ? "" : email.strip().toLowerCase(Locale.ROOT); }
    private static String safeIp(String ip) { return ip == null || ip.length() > 64 ? "unknown" : ip; }
    public record SendResult(String challengeId, int cooldownSeconds) {}
    private record Quota(String bucket, int count) {}
    private record EmailQuota(Timestamp lastSent, String bucket, int count) {}
    private record OtpRow(String email,String purpose,String customerId,Long version,String hmac,String status,int attempts,int maxAttempts,Timestamp expires) {}
    private static final class IpWindow { volatile long since; final AtomicInteger count = new AtomicInteger(); IpWindow(long since) { this.since = since; } }
}
