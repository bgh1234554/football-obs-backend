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
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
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

/**
 * 백엔드가 같은 Bunny CDN 도메인에 접속할 수 있도록 기본 경로와 보조 경로를 구성한다.
 * CDN의 엣지는 요청을 받는 서버이며, 하나의 도메인을 여러 엣지 IP가 서비스할 수 있다.
 *
 * <ol>
 *   <li>먼저 DNS(도메인 이름을 IP로 바꾸는 조회)를 통해 얻은 주소에 연결한다.</li>
 *   <li>이름 조회나 연결에 실패하면 운영자가 환경변수에 지정한 IP를 순서대로 시도한다.</li>
 *   <li>필요하면 파일에 저장한 엣지 IP 중 일부를 시도하고, 다음 조회가 이어갈 위치를 기억한다.</li>
 * </ol>
 * 각 단계에서 경기 URL과 요청 헤더는 유지한다. 어떤 연결 실패가 전환 대상인지는
 * {@link CdnRoutes#connectionFailed}에서 판별한다.
 */
@Configuration
@Slf4j
class CdnTransportConfig {
    @Bean
    CdnRoutes cdnRoutes(@Value("${api.cdn-url}") String url, @Value("${api.cdn-referer:}") String referer,
                        @Value("${api.cdn-fallback-ip:}") String configured) throws IOException {
        URI origin = URI.create(url);
        String emergency = "";
        // Pull Zone은 Bunny에서 원본 서버와 CDN 도메인을 묶는 설정이다.
        // 애플리케이션 시작 시 이 도메인의 HTTPS 요청에 사용할 목록만 JAR에서 읽어 둔다.
        if ("https".equalsIgnoreCase(origin.getScheme())
                && "obs-scoreline-overlay.b-cdn.net".equalsIgnoreCase(origin.getHost())) {
            emergency = new ClassPathResource("data/bunny-emergency-ips.txt").getContentAsString(StandardCharsets.UTF_8);
        }
        return routes(url, referer, configured, emergency);
    }

    /**
     * 기본 연결과 실패 시 차례로 시도할 보조 주소를 준비한다.
     *
     * @param url 기본 요청과 보조 경로에서 공유하는 CDN 기본 URL
     * @param referer CDN 요청에 넣을 Referer 헤더 값
     * @param configured 환경 설정의 보조 IP 목록. 쉼표로 구분하며 파일 목록보다 먼저 등록한다.
     * @param emergency 비상용 파일에서 읽은 내용. 한 줄에 주소 하나를 넣고 중복 주소는 처음 나온 순서를 유지한다.
     */
    static CdnRoutes routes(String url, String referer, String configured, String emergency) throws IOException {
        // 입력 순서와 최초 출처를 함께 보관한다. 같은 IP가 환경변수와 파일 양쪽에 있으면
        // 환경변수 순서에서 한 번만 시도하고, 사용 로그에도 environment로 기록한다.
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
    /**
     * IP 형식과 중복을 확인하고 요청 순서대로 등록한다.
     *
     * @param addresses 주소별 최초 등록 출처를 담는 맵. 처음 보는 주소를 끝에 추가한다.
     * @param value 설정에서 꺼낸 IP 한 개. 공백뿐이면 건너뛴다.
     * @param source 주소를 읽은 위치. 잘못된 값이 환경 설정과 파일 중 어디에서 왔는지 구분한다.
     */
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
        // 연결 풀은 이미 맺은 연결을 다음 요청에서 재사용한다. 새 TCP 연결을 맺을 때는
        // 기본 경로에 5초, 보조 후보 하나에 800ms를 허용해 한 후보에서 오래 기다리는 일을 줄인다.
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(pinned ? Timeout.ofMilliseconds(800) : Timeout.ofSeconds(5))
                        .setSocketTimeout(Timeout.ofSeconds(10)).build()).build();
        var builder = HttpClients.custom().setConnectionManager(manager).disableAutomaticRetries().disableCookieManagement();
        if (pinned) {
            // TCP는 지정한 IP에 연결한다. TLS 협상에서는 SNI로 원래 도메인을 알려 인증서를 선택하게 하고,
            // 그 도메인으로 인증서를 검증한다. HTTP Host도 유지해야 같은 IP의 여러 사이트 중 우리 CDN에 도달한다.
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
        // 연결 풀에서 빈 연결을 기다리는 시간이다. 기본값(3분)이면 풀이 가득 찬 동안 보조 경로로 넘어갈 시간이 사라진다.
        factory.setConnectionRequestTimeout(Duration.ofSeconds(1));
        // 연결 후 응답 데이터를 읽을 때 기다리는 시간이다. 여러 연결 시도를 합산한 시간은 fetch에서 따로 잰다.
        factory.setReadTimeout(Duration.ofSeconds(10));
        return factory;
    }

    /** 보조 후보 하나의 출처와 IP를 묶는다. 선택한 IP는 요청별 컨텍스트에 전달해 동시 요청과 분리한다. */
    record Route(String source, InetAddress ip) {
        ResponseEntity<JsonNode> fetch(RestClient first, CloseableHttpClient http, String path, Object[] variables) {
            var factory = factory(http);
            factory.setHttpContextFactory((method, uri) -> {
                var context = HttpClientContext.create();
                context.setAttribute(EDGE_ADDRESS, ip);
                return context;
            });
            var client = first.mutate().requestFactory(factory).requestInterceptor((request, body, next) -> {
                // 응답 헤더를 받은 뒤 기록하므로 403도 사용 로그에 남는다. 경기 본문 해석 성공 여부는 이후에 판별한다.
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
            // 매 호출은 기본 경로와 환경변수 첫 후보부터 시작한다. 파일만 같은 인스턴스의 경기·상대 전적 등
            // 여러 조회가 순번을 공유한다. 8초는 새 보조 시도를 시작할 수 있는 한도이며 진행 중인 요청은 계속된다.
            int fileCount = Math.min(2, file.size());
            int start = 0;
            for (int i = 0; i < preferred.size() + fileCount; i++) {
                if (!connectionFailed(last) || System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(8)) break;
                Route route;
                if (i < preferred.size()) {
                    route = preferred.get(i);
                } else {
                    // 파일 단계에 처음 도달하면 이번 호출 몫을 한꺼번에 예약한다. 예를 들어 1·2번을 예약하면
                    // 1번에서 성공해도 다음 호출은 3번부터 시작한다. 원자적 덧셈으로 동시 예약 시 순번을 유지한다.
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
        /**
         * 다른 IP에서 연결을 다시 맺어 볼 수 있는 오류를 고른다. 모두 요청을 보내기 전의 실패이며,
         * 연결 풀 대기 시간 초과도 포함한다(보조 경로는 별도 풀을 쓴다). 응답 읽기 시간 초과는 호출자에게 전달한다.
         */
        private static boolean connectionFailed(ResourceAccessException e) {
            return e.contains(ConnectTimeoutException.class) || e.contains(ConnectionRequestTimeoutException.class) || e.contains(ConnectException.class)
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
