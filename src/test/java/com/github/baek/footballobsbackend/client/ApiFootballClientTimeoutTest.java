package com.github.baek.footballobsbackend.client;

import com.github.baek.footballobsbackend.error.ApiException;
import com.github.baek.footballobsbackend.error.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static com.github.baek.footballobsbackend.config.RateLimitTestSettings.limiter;
import static org.assertj.core.api.Assertions.*;

class ApiFootballClientTimeoutTest {
    @Test
    void connectsToAlternateAddressWithOriginalHostAndReferer() throws Exception {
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
        var factory = (org.springframework.http.client.HttpComponentsClientHttpRequestFactory)
                new CdnTransportConfig().cdnRequestFactory(origin, "127.0.0.2");
        server.start();
        try {
            var client = new ApiFootballClient(origin, "https://fixture.test/", limiter("client"), factory);
            assertThat(client.getFixture(42L).path("id").asInt()).isEqualTo(42);
        } finally {
            server.stop(0);
            factory.destroy();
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
