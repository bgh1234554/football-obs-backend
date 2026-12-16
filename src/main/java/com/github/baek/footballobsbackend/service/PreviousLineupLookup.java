package com.github.baek.footballobsbackend.service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.github.baek.footballobsbackend.client.ApiFootballClient;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;

/** 현재 경기의 선발이 비어 있을 때만 팀별 직전 경기의 원본 자료를 조회한다. */
@RequiredArgsConstructor
final class PreviousLineupLookup {
    private static final Set<String> FINISHED = Set.of("FT", "AET", "PEN");
    private final ApiFootballClient apiClient;

    private record Key(long fixtureId, long teamId, long kickoff) {}
    record Source(long fixtureId, JsonNode lineup, JsonNode events, JsonNode players) {}

    // 같은 경기의 폴링과 동시 조회는 합치되, 일정이 바뀌면 킥오프 시각으로 구분한다.
    private final Cache<Key, Optional<Source>> cache = Caffeine.newBuilder()
            .maximumSize(512).expireAfterWrite(5, TimeUnit.MINUTES).build();

    Optional<Source> find(long fixtureId, long teamId, JsonNode fixture, boolean refresh) {
        long kickoff = kickoffSeconds(fixture);
        if (teamId <= 0 || kickoff <= 0) return Optional.empty();
        Key key = new Key(fixtureId, teamId, kickoff);
        return refresh ? cache.asMap().compute(key, (k, old) -> load(k, true))
                : cache.get(key, k -> load(k, false));
    }

    private Optional<Source> load(Key key, boolean refresh) {
        JsonNode recent = apiClient.getTeamFixtures(key.teamId(), false, refresh);
        long id = latestFinishedId(key, recent);
        if (id == 0) {
            // 연초의 리그와 컵은 시즌 시작 연도가 다를 수 있어 두 시즌을 함께 비교한다.
            var date = Instant.ofEpochSecond(key.kickoff()).atOffset(ZoneOffset.UTC).toLocalDate();
            id = latestFinishedId(key,
                    apiClient.getTeamHistory(key.teamId(), date.getYear(), date, refresh),
                    apiClient.getTeamHistory(key.teamId(), date.getYear() - 1, date, refresh));
        }
        if (id == 0) return Optional.empty();
        // 상세 서비스로 재진입하면 과거 경기의 부상 정보와 그 이전 경기까지 연쇄 조회할 수 있다.
        JsonNode detail = apiClient.getFixture(id, refresh);
        if (detail == null) return Optional.empty();
        for (JsonNode lineup : detail.path("lineups")) {
            if (lineup.path("team").path("id").asLong() != key.teamId()) continue;
            if (!lineup.path("startXI").isArray() || lineup.path("startXI").isEmpty()) continue;
            return Optional.of(new Source(id, lineup, forTeam(detail.path("events"), key.teamId()),
                    forTeam(detail.path("players"), key.teamId())));
        }
        return Optional.empty();
    }

    private ArrayNode forTeam(JsonNode entries, long teamId) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        for (JsonNode entry : entries) {
            if (entry.path("team").path("id").asLong() == teamId) result.add(entry);
        }
        return result;
    }

    private long latestFinishedId(Key key, JsonNode... schedules) {
        long id = 0;
        long latest = 0;
        for (JsonNode matches : schedules) {
            if (matches == null) continue;
            for (JsonNode match : matches) {
                JsonNode fixture = match.path("fixture");
                long candidate = fixture.path("id").asLong();
                long time = kickoffSeconds(fixture);
                if (candidate <= 0 || candidate == key.fixtureId() || time >= key.kickoff() || time <= latest) continue;
                if (!FINISHED.contains(fixture.path("status").path("short").asText())) continue;
                JsonNode teams = match.path("teams");
                if (teams.path("home").path("id").asLong() != key.teamId()
                        && teams.path("away").path("id").asLong() != key.teamId()) continue;
                latest = time;
                id = candidate;
            }
        }
        return id;
    }

    private long kickoffSeconds(JsonNode fixture) {
        long timestamp = fixture.path("timestamp").asLong();
        if (timestamp > 0) return timestamp;
        try {
            return OffsetDateTime.parse(fixture.path("date").asText("")).toEpochSecond();
        } catch (DateTimeParseException ignored) {
            return 0;
        }
    }
}
