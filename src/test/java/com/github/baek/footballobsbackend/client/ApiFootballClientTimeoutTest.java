package com.github.baek.footballobsbackend.client;

import com.github.baek.footballobsbackend.error.ApiException;
import com.github.baek.footballobsbackend.error.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import static com.github.baek.footballobsbackend.config.RateLimitTestSettings.limiter;
import static org.assertj.core.api.Assertions.*;

class ApiFootballClientTimeoutTest {
    // 127.0.0.2에만 서버를 띄운다. 이 주소를 서로 다른 후보 목록에 배치해
    // 동일한 Host·Referer로 도착하는지, 응답을 준 후보의 출처만 로그에 찍히는지 확인한다.
    @ParameterizedTest
    @CsvSource({
            "'127.0.0.3, 127.0.0.2',127.0.0.2,environment",
            "'127.0.0.3, 127.0.0.4',127.0.0.2,file"
    })
    @ExtendWith(OutputCaptureExtension.class)
    void connectsToAlternateAddressWithOriginalHostAndReferer(String configured, String emergency,
                                                               String source, CapturedOutput output) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.2", 0), 0);
        int port = server.getAddress().getPort();
        String origin = "http://localhost:" + port;
        server.createContext("/fixtures", exchange -> {
            try (exchange) {
                if (!("localhost:" + port).equals(exchange.getRequestHeaders().getFirst("Host"))
                        || !"https://fixture.test/".equals(exchange.getRequestHeaders().getFirst("Referer"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] body = "{\"response\":[{\"id\":42}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var routes = CdnTransportConfig.routes(origin, "https://fixture.test/", configured, emergency)) {
            var client = new ApiFootballClient(origin, limiter("client"), routes);
            assertThat(client.getFixture(42L).path("id").asInt()).isEqualTo(42);
            assertThat(output).contains("CDN fallback used source=" + source + " ip=127.0.0.2 path=/fixtures status=200")
                    .doesNotContain("ip=127.0.0.3 path=");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nextRequestContinuesWithTheNextEmergencyAddresses() throws Exception {
        // 응답할 서버를 파일의 세 번째에 둔다. 첫 호출 실패 후 두 번째 호출에서 204를 받으면
        // 파일 순번을 이어 갔고, 본문이 비어 있어도 HTTP 응답을 받은 경로에서 멈췄음을 확인할 수 있다.
        var server = HttpServer.create(new InetSocketAddress("127.0.0.2", 0), 0);
        String origin = "http://localhost:" + server.getAddress().getPort();
        server.createContext("/fixtures", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try (var routes = CdnTransportConfig.routes(origin, "", "", "127.0.0.3\n127.0.0.4\n127.0.0.2")) {
            assertThatThrownBy(() -> routes.fetch(routes.primary(), "/fixtures"))
                    .isInstanceOf(org.springframework.web.client.ResourceAccessException.class);
            assertThat(routes.fetch(routes.primary(), "/fixtures").getStatusCode().value()).isEqualTo(204);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stalledResponseTimesOutInsteadOfHoldingCacheLoaderForever() throws Exception {
        // 서버가 연결을 수락한 뒤 응답을 보류해 읽기 시간 초과를 재현한다.
        // 캐시를 채우는 호출이 대기에서 빠져나와 504에 대응하는 예외를 전달하는지 확인한다.
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fixtures", exchange -> {
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var client = new ApiFootballClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    "", limiter("client"));
            long started = System.nanoTime();
            assertThatExceptionOfType(ApiException.class).isThrownBy(() -> client.getFixture(1L))
                    .satisfies(error -> {
                        assertThat(error.getErrorCode()).isEqualTo(ErrorCode.UPSTREAM_TIMEOUT);
                        assertThat(error.getErrorCode().getStatus().value()).isEqualTo(504);
                    });
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(14));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void exhaustedPrimaryPoolFailsOverInsteadOfWaitingMinutes(CapturedOutput output) throws Exception {
        // 기본 경로 풀(경로당 5개)을 응답이 멈춘 요청으로 채운 뒤, 다음 요청이 풀 대기 시간 초과 후
        // 별도 풀을 쓰는 보조 IP로 넘어가 응답을 받는지 확인한다.
        var release = new CountDownLatch(1);
        var arrived = new CountDownLatch(5);
        var server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/slow", exchange -> {
            try (exchange) {
                arrived.countDown();
                release.await(15, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(204, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/fast", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        String origin = "http://localhost:" + server.getAddress().getPort();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(5);
        try (var routes = CdnTransportConfig.routes(origin, "", "127.0.0.1", "")) {
            for (int i = 0; i < 5; i++) pool.submit(() -> routes.fetch(routes.primary(), "/slow"));
            assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            assertThat(routes.fetch(routes.primary(), "/fast").getStatusCode().value()).isEqualTo(204);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            assertThat(output).contains("CDN fallback used source=environment ip=127.0.0.1 path=/fast status=204");
        } finally {
            release.countDown();
            pool.shutdownNow();
            server.stop(0);
        }
    }
}
