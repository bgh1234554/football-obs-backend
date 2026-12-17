package com.github.baek.footballobsbackend.service;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;

import jakarta.annotation.PreDestroy;

/** 경기 상태가 FT로 바뀌어도 마지막으로 수신한 승부차기 기록을 경기별로 유지한다. */
@Component
final class ShootoutCache {
    static final Duration TTL = Duration.ofDays(14);
    private final Cache<String, JsonNode> local;
    private final ShootoutRedis redis;

    @Autowired
    ShootoutCache(@Value("${REDIS_URL:}") String url, ObjectMapper mapper) {
        this(Ticker.systemTicker(), ShootoutRedis.open(url, mapper));
    }

    ShootoutCache(Ticker ticker) {
        this(ticker, null);
    }

    ShootoutCache(Ticker ticker, ShootoutRedis redis) {
        this.redis = redis;
        local = Caffeine.newBuilder().ticker(ticker).maximumSize(6144).expireAfterWrite(TTL).build();
    }

    @PreDestroy
    void close() {
        if (redis != null) redis.close();
    }

    record Result(Integer home, Integer away, JsonNode events) {}

    Result resolve(long fixtureId, JsonNode data) {
        JsonNode penalty = data.path("score").path("penalty");
        JsonNode events = data.path("events");
        var current = JsonNodeFactory.instance.arrayNode();
        for (JsonNode event : events) {
            if ("Goal".equals(event.path("type").asText())
                    && "Penalty Shootout".equals(event.path("comments").asText())) {
                current.add(event.<JsonNode>deepCopy());
            }
        }

        String prefix = "shootout:" + fixtureId + ":";
        String[] keys = {prefix + "home", prefix + "away", prefix + "events"};
        JsonNode[] values = {penalty.path("home"), penalty.path("away"), current};
        // 복원한 값으로 만료 시점을 연장하지 않도록 원본에 포함된 항목만 저장한다.
        for (int i = 0; i < keys.length; i++) {
            if (values[i].isNull() || values[i].isMissingNode() || (i == 2 && current.isEmpty())) {
                values[i] = null;
            } else {
                local.put(keys[i], values[i]);
            }
        }
        if (redis != null) redis.sync(fixtureId, keys, values);
        for (int i = 0; i < keys.length; i++) {
            if (values[i] == null) values[i] = local.getIfPresent(keys[i]);
        }

        // 새 목록은 정정 결과일 수 있으므로 통째로 사용한다. CDN 캐시 원본은 변경하지 않는다.
        if (current.isEmpty() && values[2] != null && values[2].isArray()) {
            var merged = JsonNodeFactory.instance.arrayNode();
            events.forEach(merged::add);
            values[2].forEach(kick -> merged.add(kick.<JsonNode>deepCopy()));
            events = merged;
        }
        return new Result(values[0] == null ? null : values[0].asInt(),
                values[1] == null ? null : values[1].asInt(), events);
    }
}
