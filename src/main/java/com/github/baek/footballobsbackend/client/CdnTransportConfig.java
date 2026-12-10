package com.github.baek.footballobsbackend.client;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.net.InetAddressUtils;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

@Configuration
class CdnTransportConfig {
    @Bean
    ClientHttpRequestFactory cdnRequestFactory(@Value("${api.cdn-url}") String cdnUrl,
                                               @Value("${api.cdn-fallback-ip:}") String fallbackIp)
            throws UnknownHostException {
        if (fallbackIp.isBlank()) return defaultFactory();

        String ip = fallbackIp.strip();
        if (!InetAddressUtils.isIPv4Address(ip) && !InetAddressUtils.isIPv6Address(ip)) {
            throw new IllegalArgumentException("CDN_FALLBACK_IP must be an IP address");
        }
        String cdnHost = URI.create(cdnUrl).getHost();
        InetAddress fallback = InetAddress.getByName(ip);
        // 원래 호스트명으로 TLS를 검증하고, TCP 연결 후보에만 보조 주소를 추가한다.
        var resolver = new SystemDefaultDnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                InetAddress[] primary = super.resolve(host);
                if (!host.equalsIgnoreCase(cdnHost) || Arrays.asList(primary).contains(fallback)) return primary;
                InetAddress[] candidates = Arrays.copyOf(primary, primary.length + 1);
                candidates[primary.length] = fallback;
                return candidates;
            }
        };
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(resolver)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(5))
                        .setSocketTimeout(Timeout.ofSeconds(10)).build())
                .build();
        var client = HttpClients.custom().setConnectionManager(manager).disableAutomaticRetries()
                .disableCookieManagement().build();
        var factory = new HttpComponentsClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(10));
        return factory;
    }

    static SimpleClientHttpRequestFactory defaultFactory() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        return factory;
    }
}
