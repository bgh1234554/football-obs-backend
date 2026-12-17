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
import lombok.extern.slf4j.Slf4j;

/** 경기 상태가 FT로 바뀌어도 마지막으로 수신한 승부차기 기록을 경기별로 유지한다. */
@Slf4j
@Component
final class ShootoutCache {
    static final Duration TTL = Duration.ofDays(14);
    private final Cache<String, JsonNode> local;
    private final ShootoutRedis redis;
    private final Cache<Long, Restoration> recentRestores;

    private enum Source { REDIS, CAFFEINE }
    private record Restoration(Source homeSource, Integer home, Source awaySource, Integer away,
                               Source eventSource, int events) {}

    @Autowired
    ShootoutCache(@Value("${REDIS_URL:}") String url, ObjectMapper mapper) {
        this(Ticker.systemTicker(), ShootoutRedis.open(url, mapper));
    }

    ShootoutCache(Ticker ticker) {
        this(ticker, null);
    }

    ShootoutCache(Ticker ticker, ShootoutRedis redis) {
        this.redis = redis;
        recentRestores = Caffeine.newBuilder().ticker(ticker).maximumSize(2048)
                .expireAfterWrite(Duration.ofMinutes(5)).build();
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
        Source[] sources = new Source[keys.length];
        // 복원한 값으로 만료 시점을 연장하지 않도록 원본에 포함된 항목만 저장한다.
        for (int i = 0; i < keys.length; i++) {
            if (values[i].isNull() || values[i].isMissingNode() || (i == 2 && current.isEmpty())) {
                values[i] = null;
                // 먼저 Redis에서 찾고 값이 없으면 아래에서 로컬 조회 결과로 출처를 확정한다.
                sources[i] = Source.REDIS;
            } else {
                local.put(keys[i], values[i]);
            }
        }
        if (redis != null) redis.sync(fixtureId, keys, values);
        for (int i = 0; i < keys.length; i++) {
            if (values[i] == null) {
                values[i] = local.getIfPresent(keys[i]);
                sources[i] = values[i] == null ? null : Source.CAFFEINE;
            }
        }

        // 새 목록은 정정 결과일 수 있으므로 통째로 사용한다. CDN 캐시 원본은 변경하지 않는다.
        if (current.isEmpty() && values[2] != null && values[2].isArray()) {
            var merged = JsonNodeFactory.instance.arrayNode();
            events.forEach(merged::add);
            values[2].forEach(kick -> merged.add(kick.<JsonNode>deepCopy()));
            events = merged;
        }
        var result = new Result(values[0] == null ? null : values[0].asInt(),
                values[1] == null ? null : values[1].asInt(), events);
        // 점수 복원이 끝나면 다음 복원 시점에 같은 점수라도 다시 기록한다.
        if (sources[0] == null && sources[1] == null) {
            if (result.home() != null || result.away() != null) recentRestores.invalidate(fixtureId);
        } else {
            logRestored(fixtureId, new Restoration(
                    sources[0], sources[0] == null ? null : result.home(),
                    sources[1], sources[1] == null ? null : result.away(),
                    sources[2], sources[2] == null ? 0 : values[2].size()));
        }
        return result;
    }

    private void logRestored(long fixtureId, Restoration restored) {
        boolean duplicate = restored.equals(recentRestores.asMap().put(fixtureId, restored));
        for (Source source : Source.values()) {
            if (restored.homeSource() != source && restored.awaySource() != source) continue;
            var logger = duplicate ? log.atDebug() : log.atInfo();
            logger.log("[SHOOTOUT_RESTORED] fixtureId={} source={} home={} away={} events={}",
                    fixtureId, source,
                    restored.homeSource() == source ? restored.home() : "-",
                    restored.awaySource() == source ? restored.away() : "-",
                    restored.eventSource() == source ? restored.events() : "-");
        }
    }
}
