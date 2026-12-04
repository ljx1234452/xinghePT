package com.commerceai.security;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class PublicOrderLimitTest {
    private static final String ORDERS = "/api/public/orders";
    private final PublicOrderLimit filter = new PublicOrderLimit(
            Clock.fixed(Instant.parse("2026-12-02T05:00:10Z"), ZoneOffset.UTC));

    @Test
    void rejectsTwentyFifthWriteFromSameIp() throws Exception {
        for (int i = 0; i < 24; i++) {
            assertThat(exchange("POST", ORDERS, "192.0.2.1").getStatus()).isEqualTo(200);
        }
        assertLimited(exchange("POST", ORDERS, "192.0.2.1"));
        assertThat(exchange("POST", ORDERS, "192.0.2.2").getStatus()).isEqualTo(200);
    }

    @Test
    void rejectsHundredAndTwentyFirstReadAcrossOrders() throws Exception {
        for (int i = 0; i < 120; i++) {
            assertThat(exchange("GET", ORDERS + "/" + i, "192.0.2.3").getStatus()).isEqualTo(200);
        }
        assertLimited(exchange("GET", ORDERS + "/next", "192.0.2.3"));
        assertThat(exchange("GET", ORDERS + "/next", "192.0.2.4").getStatus()).isEqualTo(200);
    }

    @Test
    void rejectsTwentySixthReadOfSameOrderFromSameIp() throws Exception {
        String path = ORDERS + "/same";
        for (int i = 0; i < 25; i++) {
            assertThat(exchange("GET", path, "192.0.2.5").getStatus()).isEqualTo(200);
        }
        assertLimited(exchange("GET", path, "192.0.2.5"));
        assertThat(exchange("GET", ORDERS + "/another", "192.0.2.5").getStatus()).isEqualTo(200);
    }

    @Test
    void lookupUsesNoStoreAndItsOwnIpBudgetIgnoringForwardedHeaders() throws Exception {
        String address = "192.0.2.7";
        for (int i = 0; i < 24; i++) assertThat(exchange("POST", ORDERS, address).getStatus()).isEqualTo(200);
        for (int i = 0; i < 11; i++) {
            String path = i % 2 == 0 ? PublicOrderLimit.LOOKUP_PATH : ORDERS + "/%6cookup";
            var request = new MockHttpServletRequest("POST", path);
            request.setRemoteAddr(address);
            request.addHeader("X-Forwarded-For", "198.51.100." + (i + 1));
            request.addHeader("Forwarded", "for=203.0.113." + (i + 1));
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, new MockFilterChain());
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            if (i < 10) assertThat(response.getStatus()).isEqualTo(200);
            else assertLimited(response);
        }
        assertThat(exchange("POST", PublicOrderLimit.LOOKUP_PATH, "192.0.2.8").getStatus()).isEqualTo(200);
        assertThat(exchange("POST", ORDERS, "192.0.2.8").getStatus()).isEqualTo(200);
    }

    private MockHttpServletResponse exchange(String method, String path, String address) throws Exception {
        var request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr(address);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private static void assertLimited(MockHttpServletResponse response) {
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
    }
}
