package com.commerceai.upstream;

import java.net.URI;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class UpstreamProperties {
    final boolean enabled;
    final URI baseUrl;
    final String appId;
    final String appKey;
    final Duration timeout;
    final String shopId;

    public UpstreamProperties(@Value("${xinghe.upstream.aiviphao.enabled:false}") boolean enabled,
                              @Value("${xinghe.upstream.aiviphao.base-url:https://aiviphao.com}") URI baseUrl,
                              @Value("${xinghe.upstream.aiviphao.app-id:}") String appId,
                              @Value("${xinghe.upstream.aiviphao.app-key:}") String appKey,
                              @Value("${xinghe.upstream.aiviphao.timeout-seconds:15}") int timeoutSeconds,
                              @Value("${xinghe.upstream.aiviphao.shop-id:}") String shopId) {
        this.enabled = enabled;
        this.baseUrl = baseUrl;
        this.appId = appId;
        this.appKey = appKey;
        this.timeout = Duration.ofSeconds(Math.clamp(timeoutSeconds, 1, 60));
        this.shopId = shopId;
    }
}
