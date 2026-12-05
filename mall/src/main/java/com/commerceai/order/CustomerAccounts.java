package com.commerceai.order;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 顾客账户认证、注册与会话版本校验仓储。
 *
 * <p>认证主体映射约定：登录成功后生成的 {@link CustomerLogin} 将顾客内部 UUID（{@code c.id}）存入
 * {@link UserDetails#getUsername()}，因此后续所有控制器通过 {@code principal.getName()} 拿到的即为不可变的 {@code customerId}。
 * 同时关联 {@code customer_account_access} 表对比启用状态与 {@code session_version}，支持平台封禁账号或递增版本号即时吊销已登录会话。
 */
@Repository
public class CustomerAccounts {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final SecureRandom secureRandom = new SecureRandom();

    public CustomerAccounts(JdbcTemplate jdbc, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.passwords = passwords;
    }

    /** 按规范化小写用户名加载顾客登录凭证、启用标志及会话版本号（供 Spring Security 认证链调用）。 */
    public UserDetails loadUserByUsername(String username) {
        return jdbc.query("""
                SELECT c.id, c.password_hash, COALESCE(a.enabled, TRUE) AS enabled, COALESCE(a.session_version, 0) AS version
                FROM customer_account c LEFT JOIN customer_account_access a ON a.customer_id = c.id
                WHERE c.username = ?
                """,
                (row, index) -> new CustomerLogin(row.getString("id"), row.getString("password_hash"),
                        row.getBoolean("enabled"), row.getLong("version")),
                normalize(username)).stream().findFirst().orElseThrow(() -> new UsernameNotFoundException("顾客账号不存在"));
    }

    /** 实时核验当前安全上下文中的顾客会话是否仍然有效（账号未被禁用且 {@code session_version} 未发生变更）。 */
    public boolean sessionActive(Object principal) {
        if (!(principal instanceof CustomerLogin login)) return false;
        return !jdbc.query("""
                SELECT c.id
                FROM customer_account c LEFT JOIN customer_account_access a ON a.customer_id = c.id
                WHERE c.id = ? AND COALESCE(a.enabled, TRUE) AND COALESCE(a.session_version, 0) = ?
                """, (row, index) -> row.getString("id"), login.getUsername(), login.version).isEmpty();
    }

    /** 携带 {@code ROLE_CUSTOMER} 权限与会话版本号的可序列化认证主体（{@code username} 字段实际存放 {@code customerId}）。 */
    private static final class CustomerLogin extends User {
        @Serial
        private static final long serialVersionUID = 1L;
        private final long version;

        private CustomerLogin(String id, String password, boolean enabled, long version) {
            super(id, password, enabled, true, true, true, List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER")));
            this.version = version;
        }
        long version() { return version; }
    }

    public UserDetails loadCustomerByEmail(String email) {
        return jdbc.query("""
                SELECT c.id,c.password_hash,COALESCE(a.enabled,TRUE) AS enabled,COALESCE(a.session_version,0) AS version
                FROM customer_account c LEFT JOIN customer_account_access a ON a.customer_id=c.id WHERE c.email=?
                """, (row, index) -> new CustomerLogin(row.getString(1), row.getString(2), row.getBoolean(3), row.getLong(4)),
                CustomerEmailOtpService.normalizeEmail(email)).stream().findFirst().orElse(null);
    }

    private UserDetails loadCustomerById(String id) {
        return jdbc.query("""
                SELECT c.id,c.password_hash,COALESCE(a.enabled,TRUE) AS enabled,COALESCE(a.session_version,0) AS version
                FROM customer_account c LEFT JOIN customer_account_access a ON a.customer_id=c.id WHERE c.id=?
                """, (row, index) -> new CustomerLogin(row.getString(1), row.getString(2), row.getBoolean(3), row.getLong(4)), id)
                .stream().findFirst().orElseThrow(() -> new UsernameNotFoundException("顾客账号不存在"));
    }

    public long sessionVersion(String customerId) {
        return jdbc.query("SELECT COALESCE(session_version,0) FROM customer_account_access WHERE customer_id=?",
                (r,n)->r.getLong(1), customerId).stream().findFirst().orElse(0L);
    }

    public long principalVersion(Object principal) {
        return principal instanceof CustomerLogin login ? login.version() : -1L;
    }

    @Transactional
    public UserDetails createEmailCustomer(String email) {
        String normalized = CustomerEmailOtpService.normalizeEmail(email);
        if (normalized.length() > 254) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请核对邮箱。");
        UserDetails existing = loadCustomerByEmail(normalized);
        if (existing != null) return existing;
        for (int attempt = 0; attempt < 8; attempt++) {
            byte[] secret = new byte[32]; secureRandom.nextBytes(secret);
            byte[] encoded = Base64.getUrlEncoder().withoutPadding().encode(secret);
            char[] password = new char[encoded.length];
            for (int i = 0; i < encoded.length; i++) password[i] = (char) (encoded[i] & 0xff);
            java.util.Arrays.fill(secret, (byte) 0); java.util.Arrays.fill(encoded, (byte) 0);
            String username = "m_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            String id = UUID.randomUUID().toString();
            try {
                jdbc.update("INSERT INTO customer_account (id,username,nickname,password_hash,email) VALUES (?,?,?,?,?)",
                        id, username, normalized.substring(0, Math.min(24, normalized.indexOf('@'))), passwords.encode(java.nio.CharBuffer.wrap(password)), normalized);
                return loadCustomerById(id);
            } catch (DuplicateKeyException collision) {
                UserDetails concurrent = loadCustomerByEmail(normalized);
                if (concurrent != null) return concurrent;
            } finally {
                java.util.Arrays.fill(password, '\0');
            }
        }
        UserDetails winner = loadCustomerByEmail(normalized);
        if (winner != null) return winner;
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "登录暂时不可用，请稍后重试。");
    }

    public boolean verifyCurrentPassword(String customerId, long expectedVersion, String password) {
        if (password == null || password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length > 72) return false;
        var hashes = jdbc.query("""
                SELECT c.password_hash FROM customer_account c LEFT JOIN customer_account_access a ON a.customer_id=c.id
                WHERE c.id=? AND COALESCE(a.enabled,TRUE)=TRUE AND COALESCE(a.session_version,0)=?
                """, (r,n)->r.getString(1), customerId, expectedVersion);
        return !hashes.isEmpty() && passwords.matches(password, hashes.getFirst());
    }

    @Transactional
    public void bindEmail(String customerId, long version, String email) {
        String normalized = CustomerEmailOtpService.normalizeEmail(email);
        try {
            jdbc.update("INSERT IGNORE INTO customer_account_access (customer_id) VALUES (?)", customerId);
            int changed = jdbc.update("""
                    UPDATE customer_account c JOIN customer_account_access a ON a.customer_id=c.id
                    SET c.email=? WHERE c.id=? AND c.email IS NULL AND a.enabled=TRUE AND a.session_version=?
                    """, normalized, customerId, version);
            if (changed != 1) {
                boolean occupied = !jdbc.query("SELECT id FROM customer_account WHERE email=?", (r,n)->r.getString(1), normalized).isEmpty();
                if (occupied) throw new ResponseStatusException(HttpStatus.CONFLICT, "邮箱无法绑定，请检查账号状态。");
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
        } catch (DataIntegrityViolationException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "邮箱无法绑定，请检查账号状态。");
        }
    }

    public String email(String customerId) {
        var emails = jdbc.query("SELECT email FROM customer_account WHERE id=?", (r,n)->r.getString(1), customerId);
        return emails.isEmpty() ? null : emails.getFirst();
    }

    /** 注册新顾客账号：校验用户名字符集、昵称长度及 BCrypt 72 字节密码上限，依赖唯一键约束拦截同名并发抢注。 */
    void register(String username, String nickname, String password) {
        String name = normalize(username);
        String display = nickname == null ? "" : nickname.strip();
        if (!name.matches("[a-z0-9_.-]{3,32}") || display.isEmpty() || display.codePointCount(0, display.length()) > 24
                || password == null || password.isBlank() || password.codePointCount(0, password.length()) < 8
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请核对用户名、昵称和密码。密码至少 8 个字符，且不超过 72 字节。");
        }
        try {
            jdbc.update("INSERT INTO customer_account (id, username, nickname, password_hash) VALUES (?, ?, ?, ?)",
                    UUID.randomUUID().toString(), name, display, passwords.encode(password));
        } catch (DuplicateKeyException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该用户名已注册，请登录。");
        }
    }

    public String nickname(String id) {
        return jdbc.query("SELECT nickname FROM customer_account WHERE id = ?", (row, index) -> row.getString(1), id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    private static String normalize(String username) {
        return username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
    }
}
