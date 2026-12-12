package com.github.baek.footballobsbackend.client;

import java.io.Closeable;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.net.InetAddressUtils;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@Configuration
@Slf4j
class CdnTransportConfig {
    @Bean
    CdnRoutes cdnRoutes(@Value("${api.cdn-url}") String url, @Value("${api.cdn-referer:}") String referer,
                        @Value("${api.cdn-fallback-ip:}") String configured) throws IOException {
        URI origin = URI.create(url);
        String emergency = "";
        // 공식 목록에서 가져온 주소는 이 Pull Zone의 HTTPS 연결에만 사용한다.
        if ("https".equalsIgnoreCase(origin.getScheme())
                && "obs-scoreline-overlay.b-cdn.net".equalsIgnoreCase(origin.getHost())) {
            emergency = new ClassPathResource("data/bunny-emergency-ips.txt").getContentAsString(StandardCharsets.UTF_8);
        }
        return routes(url, referer, configured, emergency);
    }

    static CdnRoutes routes(String url, String referer, String configured, String emergency) throws IOException {
        var addresses = new LinkedHashMap<InetAddress, String>();
        for (String value : configured.split(",")) addAddress(addresses, value, "environment");
        for (String value : emergency.lines().toList()) addAddress(addresses, value, "file");

        if (addresses.isEmpty()) return new CdnRoutes(client(url, referer, defaultFactory()));

        var primaryHttp = transport(false);
        var fallbackHttp = transport(true);
        var preferred = new ArrayList<Route>();
        var file = new ArrayList<Route>();
        addresses.forEach((ip, source) -> {
            var route = new Route(source, ip);
            if (source.equals("environment")) preferred.add(route);
            else file.add(route);
        });
        return new CdnRoutes(client(url, referer, factory(primaryHttp)), List.copyOf(preferred), List.copyOf(file),
                fallbackHttp, List.of(primaryHttp, fallbackHttp), new AtomicInteger());
    }
    private static void addAddress(LinkedHashMap<InetAddress, String> addresses, String value, String source)
            throws UnknownHostException {
        String ip = value.strip();
        if (ip.isEmpty()) return;
        if (!InetAddressUtils.isIPv4Address(ip) && !InetAddressUtils.isIPv6Address(ip)) {
            throw new IllegalArgumentException("Invalid CDN IP in " + source + ": " + ip);
        }
        addresses.putIfAbsent(InetAddress.getByName(ip), source);
    }

    static RestClient client(String url, String referer, ClientHttpRequestFactory factory) {
        var builder = RestClient.builder().baseUrl(url).requestFactory(factory);
        if (referer != null && !referer.isBlank()) builder.defaultHeader(HttpHeaders.REFERER, referer.strip());
        return builder.build();
    }

    private static final String EDGE_ADDRESS = "cdn.edge.address";

    private static CloseableHttpClient transport(boolean pinned) {
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(pinned ? Timeout.ofMilliseconds(800) : Timeout.ofSeconds(5))
                        .setSocketTimeout(Timeout.ofSeconds(10)).build()).build();
        var builder = HttpClients.custom().setConnectionManager(manager).disableAutomaticRetries().disableCookieManagement();
        if (pinned) {
            // IP별 연결 풀을 구분하면서 SNI, 인증서 검증과 Host에는 원래 도메인을 사용한다.
            builder.disableRedirectHandling().setRoutePlanner((target, context) -> {
                var ip = (InetAddress) context.getAttribute(EDGE_ADDRESS);
                boolean secure = target.getSchemeName().equalsIgnoreCase("https");
                int port = target.getPort() >= 0 ? target.getPort() : secure ? 443 : 80;
                var endpoint = new HttpHost(target.getSchemeName(), ip, target.getHostName(), port);
                return new HttpRoute(endpoint, null, secure);
            });
        }
        return builder.build();
    }

    private static HttpComponentsClientHttpRequestFactory factory(CloseableHttpClient http) {
        var factory = new HttpComponentsClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(10));
        return factory;
    }

    record Route(String source, InetAddress ip) {
        ResponseEntity<JsonNode> fetch(RestClient first, CloseableHttpClient http, String path, Object[] variables) {
            var factory = factory(http);
            factory.setHttpContextFactory((method, uri) -> {
                var context = HttpClientContext.create();
                context.setAttribute(EDGE_ADDRESS, ip);
                return context;
            });
            var client = first.mutate().requestFactory(factory).requestInterceptor((request, body, next) -> {
                var response = next.execute(request, body);
                log.info("CDN fallback used source={} ip={} path={} status={}", source,
                        ip.getHostAddress(), request.getURI().getPath(), response.getStatusCode().value());
                return response;
            }).build();
            return client.get().uri(path, variables).retrieve().toEntity(JsonNode.class);
        }
    }

    record CdnRoutes(RestClient primary, List<Route> preferred, List<Route> file, CloseableHttpClient fallbackHttp,
                     List<Closeable> resources, AtomicInteger cursor) implements AutoCloseable {
        CdnRoutes(RestClient primary) {
            this(primary, List.of(), List.of(), null, List.of(), new AtomicInteger());
        }

        ResponseEntity<JsonNode> fetch(RestClient first, String path, Object... variables) {
            long started = System.nanoTime();
            ResourceAccessException last;
            try {
                return first.get().uri(path, variables).retrieve().toEntity(JsonNode.class);
            } catch (ResourceAccessException e) {
                last = e;
            }
            // 환경변수는 입력 순서를 유지한다. 파일은 요청당 최대 두 개만 사용하며 다음 비상 호출부터 이어간다.
            int fileCount = Math.min(2, file.size());
            int start = 0;
            for (int i = 0; i < preferred.size() + fileCount; i++) {
                if (!connectionFailed(last) || System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(8)) break;
                Route route;
                if (i < preferred.size()) {
                    route = preferred.get(i);
                } else {
                    if (i == preferred.size()) start = Math.floorMod(cursor.getAndAdd(fileCount), file.size());
                    route = file.get((start + i - preferred.size()) % file.size());
                }
                try {
                    return route.fetch(first, fallbackHttp, path, variables);
                } catch (ResourceAccessException e) {
                    last = e;
                }
            }
            throw last;
        }
        private static boolean connectionFailed(ResourceAccessException e) {
            return e.contains(ConnectTimeoutException.class) || e.contains(ConnectException.class)
                    || e.contains(NoRouteToHostException.class) || e.contains(UnknownHostException.class);
        }

        @Override
        public void close() throws IOException {
            for (Closeable resource : resources) resource.close();
        }
    }

    static SimpleClientHttpRequestFactory defaultFactory() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        return factory;
    }
}
