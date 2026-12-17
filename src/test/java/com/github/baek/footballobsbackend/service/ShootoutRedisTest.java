package com.github.baek.footballobsbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.baek.footballobsbackend.client.ApiFootballClient;
import com.github.baek.footballobsbackend.error.GlobalExceptionAdvice;
import com.github.baek.footballobsbackend.web.FixtureController;
import com.github.benmanes.caffeine.cache.Ticker;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.Transaction;
import redis.clients.jedis.exceptions.JedisDataException;

@ExtendWith(OutputCaptureExtension.class)
class ShootoutRedisTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final JedisPool pool = mock(JedisPool.class);
    private final ShootoutCache cache = new ShootoutCache(Ticker.systemTicker(), new ShootoutRedis(pool, mapper));

    @Test
    void unexpectedReplyFallsBackWithoutLoggingSuccess(CapturedOutput output) throws Exception {
        var client = mock(Jedis.class);
        var tx = mock(Transaction.class);
        when(pool.getResource()).thenReturn(client);
        when(client.multi()).thenReturn(tx);
        when(tx.exec()).thenReturn(List.of("OK", "FAILED", "[]"));
        cache.resolve(1, mapper.readTree("""
                {"score":{"penalty":{"home":4,"away":5}}}
                """));
        assertThat(cache.resolve(1, mapper.createObjectNode()).away()).isEqualTo(5);
        assertThat(output.getAll()).contains("ShootoutCacheException").doesNotContain("[SHOOTOUT_SAVED]");
    }

    @Test
    void commandErrorInsideTransactionKeepsOriginalValues(CapturedOutput output) throws Exception {
        var client = mock(Jedis.class);
        var tx = mock(Transaction.class);
        when(pool.getResource()).thenReturn(client);
        when(client.multi()).thenReturn(tx);
        when(tx.exec()).thenReturn(List.of("3", new JedisDataException("write failed"), "[]"));
        var result = cache.resolve(1, mapper.readTree("""
                {"score":{"penalty":{"away":5}}}
                """));
        assertThat(result.home()).isNull();
        assertThat(result.away()).isEqualTo(5);
        assertThat(output.getAll()).contains("JedisDataException").doesNotContain("[SHOOTOUT_SAVED]");
    }

    @Test
    void programmingErrorReachesGlobalAdvice(CapturedOutput output) throws Exception {
        var api = mock(ApiFootballClient.class);
        when(api.getFixture(1L)).thenReturn(mapper.createObjectNode());
        var bug = new NullPointerException("unexpected bug");
        when(pool.getResource()).thenThrow(bug);
        var service = new FixtureService(api, null, null, cache);
        var mvc = MockMvcBuilders.standaloneSetup(new FixtureController(service, null))
                .setControllerAdvice(new GlobalExceptionAdvice()).build();
        mvc.perform(get("/api/fixtures/1"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(result -> assertThat(result.getResolvedException()).isSameAs(bug));
        assertThat(output.getAll()).doesNotContain("Shootout Redis unavailable");
    }
}
