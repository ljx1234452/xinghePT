package com.commerceai.upstream;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AiviphaoSignerTest {
    @Test
    void signsDecodedPhpFormWithNestedSkuAndZero() throws Exception {
        var sku = new LinkedHashMap<String, String>();
        sku.put("时长", "月付");
        sku.put("档位", "Plus + Codex");
        var fields = Map.of("sku", sku, "device", 0, "coupon", "", "sign", "old", "app_key", "old-key");
        String decoded = "app_id=merchant&device=0&sku[时长]=月付&sku[档位]=Plus + Codex&key=dummy+key".replace("dummy+key", "dummy key");
        String signature = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(decoded.getBytes(StandardCharsets.UTF_8)));

        String body = AiviphaoSigner.form(fields, "merchant", "dummy+key");

        assertThat(body).isEqualTo("app_id=merchant&device=0&sku%5B%E6%97%B6%E9%95%BF%5D=%E6%9C%88%E4%BB%98"
                + "&sku%5B%E6%A1%A3%E4%BD%8D%5D=Plus+%2B+Codex&sign=" + signature);
    }
}
