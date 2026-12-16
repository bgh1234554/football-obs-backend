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

    // fixtureId는 지금 보고 있는 경기다. 같은 팀이라도 다른 경기를 열면 직전 경기가 달라진다.
    private record Key(long fixtureId, long teamId, long kickoff) {}
    // Source의 fixtureId는 명단을 제공한 경기다. 프런트는 이 값으로 지난 경기 편집값을 구분한다.
    record Source(long fixtureId, JsonNode lineup, JsonNode events, JsonNode players) {}

    // 같은 경기의 폴링과 동시 조회는 합치되, 일정이 바뀌면 킥오프 시각으로 구분한다.
    private final Cache<Key, Optional<Source>> cache = Caffeine.newBuilder()
            .maximumSize(512).expireAfterWrite(5, TimeUnit.MINUTES).build();

    /**
     * 한 팀에 대해서만 직전 경기의 명단과 기록을 찾는다.
     * 일반 폴링은 선발이 없는 결과도 잠시 재사용한다. 수동 새로고침은 이 캐시와
     * 하위 HTTP 응답 캐시를 모두 갱신해야 나중에 등록된 명단을 바로 읽을 수 있다.
     * 조회 중 예외가 발생하면 compute가 기존 값을 유지하고 FixtureService가 현재 명단을 반환한다.
     */
    Optional<Source> find(long fixtureId, long teamId, JsonNode fixture, boolean refresh) {
        long kickoff = kickoffSeconds(fixture);
        if (teamId <= 0 || kickoff <= 0) return Optional.empty();
        Key key = new Key(fixtureId, teamId, kickoff);
        return refresh ? cache.asMap().compute(key, (k, old) -> load(k, true))
                : cache.get(key, k -> load(k, false));
    }

    private Optional<Source> load(Key key, boolean refresh) {
        // 보통은 최근 일정에 직전 경기가 있다. 이 경우 시즌별 요청 없이 상세 한 건만 추가로 조회한다.
        // 두 조회는 기준 시점이 다르다. last는 요청을 보낸 지금을 기준으로 한 최근 경기다.
        // 예를 들어 12월에 3월 경기를 열면 최근 여섯 경기가 전부 3월 이후일 수 있다.
        // 반대로 최근 일정에 기준 시각보다 이른 종료 경기가 이미 있다면 그보다 오래된 일정을
        // 추가로 읽어도 가장 가까운 후보가 달라지지 않으므로 이 경로에서 끝낸다.
        JsonNode recent = apiClient.getTeamFixtures(key.teamId(), false, refresh);
        long id = latestFinishedId(key, recent);
        if (id == 0) {
            // 연초의 리그와 컵은 시즌 시작 연도가 다를 수 있어 두 시즌을 함께 비교한다.
            // API의 날짜 필터는 일 단위다. UTC 기준으로 당일까지 포함하고 아래에서 시각을 비교한다.
            var date = Instant.ofEpochSecond(key.kickoff()).atOffset(ZoneOffset.UTC).toLocalDate();
            // 예를 들어 1월에 열린 경기의 직전 리그전은 전년도에 시작한 시즌에,
            // 직전 컵 경기는 올해 시즌에 속할 수 있다. 한 시즌에서 찾았다고 즉시 반환하면
            // 다른 시즌의 더 가까운 경기를 놓친다. 두 응답을 한 번의 최댓값 비교에 넣는다.
            id = latestFinishedId(key,
                    apiClient.getTeamHistory(key.teamId(), date.getYear(), date, refresh),
                    apiClient.getTeamHistory(key.teamId(), date.getYear() - 1, date, refresh));
        }
        if (id == 0) return Optional.empty();
        // 상세 서비스로 재진입하면 과거 경기의 부상 정보와 그 이전 경기까지 연쇄 조회할 수 있다.
        JsonNode detail = apiClient.getFixture(id, refresh);
        if (detail == null) return Optional.empty();
        // 직전 경기에 선발 정보가 없더라도 더 오래된 경기의 명단으로 건너뛰지 않는다.
        for (JsonNode lineup : detail.path("lineups")) {
            if (lineup.path("team").path("id").asLong() != key.teamId()) continue;
            if (!lineup.path("startXI").isArray() || lineup.path("startXI").isEmpty()) continue;
            return Optional.of(new Source(id, lineup, forTeam(detail.path("events"), key.teamId()),
                    forTeam(detail.path("players"), key.teamId())));
        }
        return Optional.empty();
    }

    // 지난 경기에서는 홈과 원정이 뒤바뀔 수 있다. 당시 상대 팀의 카드나 평점은 섞지 않는다.
    private ArrayNode forTeam(JsonNode entries, long teamId) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        for (JsonNode entry : entries) {
            if (entry.path("team").path("id").asLong() == teamId) result.add(entry);
        }
        return result;
    }

    /**
     * 일정의 정렬 순서와 무관하게 기준 시각보다 이른 종료 경기 중 가장 늦은 경기를 고른다.
     * 연기된 경기가 일정에 다시 포함될 수 있어 ID와 킥오프를 따로 확인한다.
     * 후보가 없으면 실제 경기 ID로 쓰이지 않는 0을 반환한다.
     */
    private long latestFinishedId(Key key, JsonNode... schedules) {
        long id = 0;
        long latest = 0;
        for (JsonNode matches : schedules) {
            if (matches == null) continue;
            for (JsonNode match : matches) {
                JsonNode fixture = match.path("fixture");
                // 날짜 범위의 마지막 날도 응답에 들어온다. 같은 날 15시와 20시 경기가 있을 때
                // 20시 경기를 조회하면 15시 경기는 후보이고, 20시 이후는 후보가 아니다.
                // 현재 경기의 시간이 변경돼 과거로 보이더라도 ID가 같으면 자기 자신이므로 제외한다.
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

    // 초 단위 타임스탬프를 우선하고 날짜 문자열만 넘어오면 원본 시차를 반영한다.
    // 둘 다 해석할 수 없을 때 현재 시각을 대신 쓰면 미래 경기를 잘못 고를 수 있다.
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
