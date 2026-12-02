package com.commerceai.upstream;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

final class AiviphaoSigner {
    private AiviphaoSigner() {}

    static String form(Map<String, ?> fields, String appId, String key) {
        var sorted = new TreeMap<String, Object>(fields);
        sorted.put("app_id", appId);
        sorted.remove("sign");
        sorted.remove("app_key");
        sorted.entrySet().removeIf(entry -> entry.getValue() == null || "".equals(entry.getValue()));
        StringBuilder body = new StringBuilder();
        sorted.forEach((name, value) -> {
            if (value instanceof Map<?, ?> attributes) {
                attributes.forEach((attribute, option) -> append(body, name + "[" + attribute + "]", option));
            } else {
                append(body, name, value);
            }
        });
        String signed = URLDecoder.decode((body + "&key=" + key).replaceAll("%(?![0-9a-fA-F]{2})", "%25"),
                StandardCharsets.UTF_8);
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(signed.getBytes(StandardCharsets.UTF_8));
            return body + "&sign=" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void append(StringBuilder body, String name, Object value) {
        if (value == null) return;
        if (!body.isEmpty()) body.append('&');
        body.append(encode(name)).append('=').append(encode(String.valueOf(value)));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("*", "%2A");
    }
}
