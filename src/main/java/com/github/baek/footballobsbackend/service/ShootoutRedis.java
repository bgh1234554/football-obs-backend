package com.github.baek.footballobsbackend.service;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import lombok.extern.slf4j.Slf4j;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.util.JedisURIHelper;

/** Render Key Value 연결을 관리하고 장애가 발생하면 잠시 로컬 캐시만 사용한다. */
@Slf4j
final class ShootoutRedis implements AutoCloseable {
    /** Redis가 명령에 맞지 않는 응답을 반환한 경우에만 로컬 캐시로 전환한다. */
    private static final class ShootoutCacheException extends Exception {
        ShootoutCacheException(String message) {
            super(message);
        }
    }

    private record Saved(JsonNode home, JsonNode away, JsonNode events) {}

    private final Cache<Long, Saved> recentWrites = Caffeine.newBuilder()
            .maximumSize(2048).expireAfterWrite(Duration.ofMinutes(5)).build();
    private final JedisPool pool;
    private final ObjectMapper mapper;
    private final AtomicBoolean connected = new AtomicBoolean();
    private volatile long retryAt = System.nanoTime();

    static ShootoutRedis open(String url, ObjectMapper mapper) {
        if (url == null || url.isBlank()) return null;
        try {
            URI uri = URI.create(url.trim());
            if (uri.getHost() == null || !(JedisURIHelper.isRedisScheme(uri) || JedisURIHelper.isRedisSSLScheme(uri))) {
                log.warn("Invalid REDIS_URL, using local shootout cache");
                return null;
            }
            var config = new JedisPoolConfig();
            config.setMaxTotal(4);
            config.setMaxWait(Duration.ofMillis(50));
            return new ShootoutRedis(new JedisPool(config, uri, 300, 300), mapper);
        } catch (IllegalArgumentException | JedisException ex) {
            log.warn("Invalid REDIS_URL, using local shootout cache");
            return null;
        }
    }

    ShootoutRedis(JedisPool pool, ObjectMapper mapper) {
        this.pool = pool;
        this.mapper = mapper;
    }

    // 같은 경기의 세 항목을 한 번에 처리한다. 응답에 없는 항목은 읽기만 한다.
    void sync(long fixtureId, String[] keys, JsonNode[] values) {
        if (System.nanoTime() - retryAt < 0) return;
        try (var client = pool.getResource()) {
            List<?> results;
            if (values[0] == null && values[1] == null && values[2] == null) {
                results = client.mget(keys);
            } else {
                try (var tx = client.multi()) {
                    for (int i = 0; i < keys.length; i++) {
                        if (values[i] == null) tx.get(keys[i]);
                        else tx.setex(keys[i], ShootoutCache.TTL.toSeconds(), values[i].toString());
                    }
                    results = tx.exec();
                }
            }
            // EXEC는 개별 명령 오류를 결과 목록에 담아 반환할 수 있다.
            if (results == null || results.size() != keys.length) {
                throw new ShootoutCacheException("Unexpected reply count");
            }
            JsonNode[] resolved = values.clone();
            for (int i = 0; i < keys.length; i++) {
                Object reply = results.get(i);
                if (reply instanceof JedisException error) throw error;
                if (values[i] != null) {
                    if (!"OK".equals(reply)) throw new ShootoutCacheException("Unexpected SETEX response");
                } else if (reply instanceof String json) {
                    JsonNode value = mapper.readTree(json);
                    if (i == 2 ? !value.isArray() : value.asInt(-1) < 0) {
                        throw new ShootoutCacheException("Invalid shootout data");
                    }
                    resolved[i] = value;
                } else if (reply != null) {
                    throw new ShootoutCacheException("Unexpected GET response");
                }
            }
            // 모든 결과가 유효할 때만 복원값을 반영하고 원본에 있던 항목만 저장 로그에 남긴다.
            if (values[0] != null || values[1] != null || values[2] != null) {
                logSaved(fixtureId, new Saved(values[0], values[1], values[2]));
            }
            System.arraycopy(resolved, 0, values, 0, values.length);
            if (connected.compareAndSet(false, true)) log.info("Shootout Redis connected");
        } catch (JedisException | ShootoutCacheException | JsonProcessingException ex) {
            retryAt = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            connected.set(false);
            recentWrites.invalidateAll();
            log.warn("Shootout Redis unavailable, using local cache ({}) fixtureId={}", ex.getClass().getSimpleName(), fixtureId);
        }
    }

    // 같은 내용의 연속 저장은 INFO에서 생략하고 점수나 킥 기록이 바뀌면 즉시 표시한다.
    private void logSaved(long fixtureId, Saved saved) {
        boolean duplicate = saved.equals(recentWrites.asMap().put(fixtureId, saved));
        var logger = duplicate ? log.atDebug() : log.atInfo();
        logger.log("[SHOOTOUT_SAVED] fixtureId={} home={} away={} events={} ttlSeconds={}",
                fixtureId, saved.home() == null ? "-" : saved.home().asInt(),
                saved.away() == null ? "-" : saved.away().asInt(),
                saved.events() == null ? "-" : saved.events().size(), ShootoutCache.TTL.toSeconds());
    }

    @Override
    public void close() {
        pool.close();
    }
}
