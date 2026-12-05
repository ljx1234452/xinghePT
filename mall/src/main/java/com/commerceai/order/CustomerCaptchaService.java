package com.commerceai.order;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

/** PNG-only, one-use captcha with database-backed atomic consumption. */
@Service
public class CustomerCaptchaService {
    private static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final Map<Character, String[]> GLYPHS = Map.ofEntries(
            Map.entry('2', glyph("01110","10001","00001","00010","00100","01000","11111")),
            Map.entry('3', glyph("11110","00001","00001","01110","00001","00001","11110")),
            Map.entry('4', glyph("00010","00110","01010","10010","11111","00010","00010")),
            Map.entry('5', glyph("11111","10000","10000","11110","00001","00001","11110")),
            Map.entry('6', glyph("01111","10000","10000","11110","10001","10001","01110")),
            Map.entry('7', glyph("11111","00001","00010","00100","01000","01000","01000")),
            Map.entry('8', glyph("01110","10001","10001","01110","10001","10001","01110")),
            Map.entry('9', glyph("01110","10001","10001","01111","00001","00001","11110")),
            Map.entry('A', glyph("01110","10001","10001","11111","10001","10001","10001")),
            Map.entry('B', glyph("11110","10001","10001","11110","10001","10001","11110")),
            Map.entry('C', glyph("01111","10000","10000","10000","10000","10000","01111")),
            Map.entry('D', glyph("11110","10001","10001","10001","10001","10001","11110")),
            Map.entry('E', glyph("11111","10000","10000","11110","10000","10000","11111")),
            Map.entry('F', glyph("11111","10000","10000","11110","10000","10000","10000")),
            Map.entry('G', glyph("01111","10000","10000","10111","10001","10001","01111")),
            Map.entry('H', glyph("10001","10001","10001","11111","10001","10001","10001")),
            Map.entry('J', glyph("00111","00010","00010","00010","10010","10010","01100")),
            Map.entry('K', glyph("10001","10010","10100","11000","10100","10010","10001")),
            Map.entry('L', glyph("10000","10000","10000","10000","10000","10000","11111")),
            Map.entry('M', glyph("10001","11011","10101","10101","10001","10001","10001")),
            Map.entry('N', glyph("10001","11001","10101","10011","10001","10001","10001")),
            Map.entry('P', glyph("11110","10001","10001","11110","10000","10000","10000")),
            Map.entry('Q', glyph("01110","10001","10001","10001","10101","10010","01101")),
            Map.entry('R', glyph("11110","10001","10001","11110","10100","10010","10001")),
            Map.entry('S', glyph("01111","10000","10000","01110","00001","00001","11110")),
            Map.entry('T', glyph("11111","00100","00100","00100","00100","00100","00100")),
            Map.entry('U', glyph("10001","10001","10001","10001","10001","10001","01110")),
            Map.entry('V', glyph("10001","10001","10001","10001","10001","01010","00100")),
            Map.entry('W', glyph("10001","10001","10001","10101","10101","10101","01010")),
            Map.entry('X', glyph("10001","10001","01010","00100","01010","10001","10001")),
            Map.entry('Y', glyph("10001","10001","01010","00100","00100","00100","00100")),
            Map.entry('Z', glyph("11111","00001","00010","00100","01000","10000","11111")));

    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();
    private final TransactionTemplate tx;
    private final byte[] secret;
    private final org.springframework.core.env.Environment environment;

    public CustomerCaptchaService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                  @org.springframework.beans.factory.annotation.Value("${xinghe.mail.otp.hmac-secret:}") String secret,
                                  org.springframework.core.env.Environment environment) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.secret = key(secret);
        this.environment = environment;
    }

    public Captcha issue(String ip) {
        CaptchaWithAnswer generated = create(ip);
        return new Captcha(generated.challengeId(), generated.image());
    }

    CaptchaWithAnswer issueForTest(String ip) {
        if (!environment.acceptsProfiles(org.springframework.core.env.Profiles.of("test")))
            throw new IllegalStateException("Test captcha vectors are unavailable outside the test profile");
        return create(ip);
    }

    private CaptchaWithAnswer create(String ip) {
        String id = UUID.randomUUID().toString();
        StringBuilder answer = new StringBuilder(4);
        for (int i = 0; i < 4; i++) answer.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        String code = answer.toString();
        String hmac = hmac("captcha|" + id + "|" + code);
        tx.executeWithoutResult(status -> jdbc.update("INSERT INTO customer_captcha (id, code_hmac, request_ip, expires_at) VALUES (?, ?, ?, ?)",
                id, hmac, safeIp(ip), Timestamp.from(Instant.now().plusSeconds(300))));
        return new CaptchaWithAnswer(id, "data:image/png;base64," + Base64.getEncoder().encodeToString(png(code)), code);
    }

    /** An incorrect answer also consumes the challenge, so retries require a fresh image. */
    public boolean consume(String id, String answer, String ip) {
        if (id == null || answer == null || id.length() > 36 || answer.length() > 12) return false;
        return Boolean.TRUE.equals(tx.execute(status -> {
            var rows = jdbc.query("SELECT code_hmac, request_ip FROM customer_captcha WHERE id = ? FOR UPDATE",
                    (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, id);
            if (rows.isEmpty()) return false;
            int changed = jdbc.update("UPDATE customer_captcha SET consumed_at = NOW(6) WHERE id = ? AND consumed_at IS NULL AND expires_at > NOW(6)", id);
            if (changed != 1) return false;
            var row = rows.getFirst();
            String calculated = hmac("captcha|" + id + "|" + answer.strip().toUpperCase(java.util.Locale.ROOT));
            return safeIp(ip).equals(row[1]) && java.security.MessageDigest.isEqual(
                    calculated.getBytes(StandardCharsets.US_ASCII), row[0].getBytes(StandardCharsets.US_ASCII));
        }));
    }

    String hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException("OTP security configuration unavailable"); }
    }

    private byte[] key(String configured) {
        if (configured != null && configured.getBytes(StandardCharsets.UTF_8).length >= 32)
            return configured.getBytes(StandardCharsets.UTF_8);
        // Disabled/local profiles get a process-local random key; deployments must configure a shared secret.
        byte[] ephemeral = new byte[32]; random.nextBytes(ephemeral); return ephemeral;
    }
    private static String safeIp(String ip) { return ip == null || ip.length() > 64 ? "unknown" : ip; }
    private static String[] glyph(String... rows) { return rows; }

    static byte[] png(String code) {
        int w = 160, h = 56;
        byte[] pixels = new byte[h * (w + 1)];
        for (int y = 0; y < h; y++) { pixels[y * (w + 1)] = 0; java.util.Arrays.fill(pixels, y * (w + 1) + 1, (y + 1) * (w + 1), (byte) 246); }
        for (int i = 0; i < code.length(); i++) {
            String[] glyph = GLYPHS.get(code.charAt(i));
            int ox = 12 + i * 37;
            for (int gy = 0; gy < 7; gy++) for (int gx = 0; gx < 5; gx++) if (glyph[gy].charAt(gx) == '1')
                for (int sy = 0; sy < 5; sy++) for (int sx = 0; sx < 5; sx++) {
                    int x = ox + gx * 5 + sx, y = 9 + gy * 5 + sy;
                    pixels[y * (w + 1) + 1 + x] = 35;
                }
        }
        try {
            var out = new ByteArrayOutputStream();
            out.write(new byte[]{(byte)137,80,78,71,13,10,26,10});
            ByteBuffer ihdr = ByteBuffer.allocate(13).putInt(w).putInt(h).put((byte)8).put((byte)0).put((byte)0).put((byte)0).put((byte)0);
            chunk(out, "IHDR", ihdr.array());
            var compressed = new ByteArrayOutputStream();
            try (var deflater = new DeflaterOutputStream(compressed)) { deflater.write(pixels); }
            chunk(out, "IDAT", compressed.toByteArray()); chunk(out, "IEND", new byte[0]);
            return out.toByteArray();
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }
    private static void chunk(ByteArrayOutputStream out, String name, byte[] body) throws java.io.IOException {
        byte[] type = name.getBytes(StandardCharsets.US_ASCII);
        out.write(ByteBuffer.allocate(4).putInt(body.length).array()); out.write(type); out.write(body);
        CRC32 crc = new CRC32(); crc.update(type); crc.update(body); out.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }
    public record Captcha(String challengeId, String image) {}
    record CaptchaWithAnswer(String challengeId, String image, String answer) {}
}
