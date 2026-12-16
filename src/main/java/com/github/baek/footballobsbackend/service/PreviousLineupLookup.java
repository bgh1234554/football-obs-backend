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

    // 캐시에 키가 없는 상태와 Optional.empty()가 저장된 상태는 의미가 다르다.
    //   키 없음           → 첫 요청이거나 항목이 만료돼 다시 조회해야 한다.
    //   Optional.empty() → 조회는 끝났지만 직전 경기나 그 팀의 선발 자료를 찾지 못했다.
    //   Optional.of(...) → 지난 선발과 그 경기에서 가져온 기록을 함께 재사용한다.
    // 빈 결과까지 기억하는 방식을 음성 캐싱(negative caching)이라고 한다. 빈 결과를 저장하지
    // 않으면 명단이 없는 동안 폴링할 때마다 두 시즌의 일정까지 다시 요청할 수 있다.
    // expireAfterWrite는 읽을 때마다 연장되지 않는다. 20시에 저장한 빈 결과를 20시 4분에
    // 읽어도 20시 5분부터는 다시 조회할 수 있다. 킥오프가 바뀌면 키가 달라져 즉시 재조회한다.
    private final Cache<Key, Optional<Source>> cache = Caffeine.newBuilder()
            .maximumSize(512).expireAfterWrite(5, TimeUnit.MINUTES).build();

    /**
     * 한 팀에 대해서만 직전 경기의 명단과 기록을 찾는다.
     * 일반 폴링은 선발이 없는 결과도 잠시 재사용한다. 수동 새로고침은 이 캐시와
     * 하위 HTTP 응답 캐시를 모두 갱신해야 나중에 등록된 명단을 바로 읽을 수 있다.
     * 조회 중 예외가 발생하면 compute가 기존 값을 유지하고 FixtureService가 현재 명단을 반환한다.
     *
     * @param fixtureId 이번에 화면에서 열어 본 경기의 ID
     * @param teamId 직전 명단을 가져올 팀 ID. 직전 경기에서는 홈과 원정이 바뀌어도 같은 ID를 찾는다.
     * @param fixture 현재 경기 상세 안의 fixture 노드. 직전 경기를 판별할 킥오프와 캐시 키를 얻는다.
     * @param refresh {@code false}면 명단이 없었던 결과도 최대 5분간 재사용한다. {@code true}면 저장된 결과와 무관하게
     *     일정과 필요한 경기 상세를 다시 읽어 다음 일반 조회에 쓸 결과를 교체한다.
     */
    Optional<Source> find(long fixtureId, long teamId, JsonNode fixture, boolean refresh) {
        long kickoff = kickoffSeconds(fixture);
        if (teamId <= 0 || kickoff <= 0) return Optional.empty();
        Key key = new Key(fixtureId, teamId, kickoff);
        // 일반 요청의 get은 값이 없을 때만 load를 실행한다. 동시에 같은 키를 요청해도
        // 첫 조회가 정상적으로 만든 값은 뒤에서 기다리던 요청들이 공유한다.
        // 수동 갱신의 compute는 기존 값이 Optional.empty()여도 load를 다시 실행한다.
        // invalidate 후 get을 따로 호출하면 그 사이에 일반 폴링이 먼저 빈자리를 채울 수 있다.
        // 한 연산 안에서 교체해야 강제 조회 결과가 다음 일반 폴링의 기준이 된다.
        return refresh ? cache.asMap().compute(key, (k, old) -> load(k, true))
                : cache.get(key, k -> load(k, false));
    }

    /**
     * 직전 명단 캐시를 채울 자료를 찾는다. 이 메서드에 진입해도 HTTP 응답 캐시는 남아 있을 수 있다.
     *
     * @param key 현재 경기 ID, 대상 팀 ID, 기준 킥오프(유닉스 초)를 묶은 조회 조건
     * @param refresh {@code false}면 일정과 상세의 HTTP 캐시를 허용한다. {@code true}면 각 요청을 CDN에 다시 보낸다.
     */
    private Optional<Source> load(Key key, boolean refresh) {
        // 보통은 최근 일정에 직전 경기가 있다. 이 경우 시즌별 요청 없이 상세 한 건만 추가로 조회한다.
        // 두 조회는 기준 시점이 다르다. last는 요청을 보낸 지금을 기준으로 한 최근 경기다.
        // 예를 들어 12월에 3월 경기를 열면 최근 여섯 경기가 전부 3월 이후일 수 있다.
        // 반대로 최근 일정에 기준 시각보다 이른 종료 경기가 이미 있다면 그보다 오래된 일정을
        // 추가로 읽어도 가장 가까운 후보가 달라지지 않으므로 이 경로에서 끝낸다.
        // 최근 일정, 기간별 일정, 경기 상세는 서로 다른 URI로 HTTP 캐시에 저장된다.
        // 예를 들어 일정에는 이미 직전 경기가 있었지만 상세에 선발이 늦게 올라왔다면
        // 일정만 새로 읽어서는 같은 ID의 오래된 상세를 다시 받는다. 세 경로 모두 refresh를 넘긴다.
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
    /**
     * 직전 명단을 가져온 팀의 기록만 추린다.
     *
     * @param entries 직전 경기의 이벤트 또는 선수 통계 배열. 양 팀의 기록이 섞여 있다.
     * @param teamId 기록을 남길 팀의 ID. 당시 홈·원정 구분과 관계없이 비교한다.
     */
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
     *
     * @param key 제외할 현재 경기 ID, 참가해야 하는 팀 ID와 후보 시각의 상한(미포함)
     * @param schedules 최근 일정 한 개 또는 시즌별 일정 배열 여러 개. 배열 순서와 무관하게 가장 늦게 시작한 종료 경기를 찾는다.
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
