package com.github.baek.footballobsbackend.service;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

/** Render Key Value 연결을 관리하고 장애가 발생하면 잠시 로컬 캐시만 사용한다. */
@Slf4j
final class ShootoutRedis implements AutoCloseable {
    private final JedisPool pool;
    private final ObjectMapper mapper;
    private final AtomicBoolean connected = new AtomicBoolean();
    private volatile long retryAt = System.nanoTime();

    static ShootoutRedis open(String url, ObjectMapper mapper) {
        if (url == null || url.isBlank()) return null;
        try {
            var config = new JedisPoolConfig();
            config.setMaxTotal(4);
            config.setMaxWait(Duration.ofMillis(50));
            return new ShootoutRedis(new JedisPool(config, URI.create(url.trim()), 300, 300), mapper);
        } catch (RuntimeException ex) {
            log.warn("Invalid REDIS_URL, using local shootout cache");
            return null;
        }
    }

    private ShootoutRedis(JedisPool pool, ObjectMapper mapper) {
        this.pool = pool;
        this.mapper = mapper;
    }

    // 같은 경기의 세 항목을 한 번에 처리한다. 응답에 없는 항목은 읽기만 한다.
    void sync(String[] keys, JsonNode[] values) {
        if (System.nanoTime() - retryAt < 0) return;
        try (var client = pool.getResource()) {
            List<String> results;
            if (values[0] == null && values[1] == null && values[2] == null) {
                results = client.mget(keys);
            } else {
                try (var tx = client.multi()) {
                    for (int i = 0; i < keys.length; i++) {
                        if (values[i] == null) tx.get(keys[i]);
                        else tx.setex(keys[i], ShootoutCache.TTL.toSeconds(), values[i].toString());
                    }
                    var replies = tx.exec();
                    results = replies.stream().map(String.class::cast).toList();
                }
            }
            for (int i = 0; i < keys.length; i++) {
                if (values[i] == null && results.get(i) != null) {
                    values[i] = mapper.readTree(results.get(i));
                }
            }
            if (connected.compareAndSet(false, true)) log.info("Shootout Redis connected");
        } catch (RuntimeException | JsonProcessingException ex) {
            retryAt = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            connected.set(false);
            log.warn("Shootout Redis unavailable, using local cache ({})", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void close() {
        pool.close();
    }
}
