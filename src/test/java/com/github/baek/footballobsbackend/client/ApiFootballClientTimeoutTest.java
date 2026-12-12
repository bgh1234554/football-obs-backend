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
}
