package com.github.baek.footballobsbackend.client;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import com.github.baek.footballobsbackend.config.UpstreamRateLimiter;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.baek.footballobsbackend.error.ApiException;
import com.github.baek.footballobsbackend.error.ErrorCode;
import com.github.baek.footballobsbackend.util.MojibakeRepair;

import lombok.extern.slf4j.Slf4j;

/**
 * BunnyCDN 프록시를 통해 API Football v3를 호출하는 HTTP 클라이언트.
 *
 * [왜 BunnyCDN을 거치는가?]
 * API Football의 API 키(x-apisports-key)를 프론트에 노출하지 않기 위해
 * BunnyCDN Edge Script에서 헤더를 주입함. 따라서 이 클래스에서는 API 키를 직접 다루지 않음.
 *
 * [역할 범위]
 * 이 클래스는 API 호출 + 응답의 "response" 배열 추출과 검색용 paging 보존을 담당.
 * JSON 파싱 및 DTO 조립은 FixtureService에서 처리.
 */
@Slf4j
@Component
public class ApiFootballClient {

    private final RestClient restClient;
    private final UpstreamRateLimiter upstreamRateLimiter;
    private final DefaultUriBuilderFactory uriFactory;
    private final CdnResponseCache responseCache = new CdnResponseCache();

    public ApiFootballClient(String cdnUrl, String cdnReferer, UpstreamRateLimiter upstreamRateLimiter) {
        this(cdnUrl, cdnReferer, upstreamRateLimiter, CdnTransportConfig.defaultFactory());
    }

    /** 운영에서는 모든 클라이언트 호출이 Spring이 주입한 같은 외부 제한기를 공유한다. */
    @Autowired
    public ApiFootballClient(@Value("${api.cdn-url}") String cdnUrl,
                             @Value("${api.cdn-referer:}") String cdnReferer,
                             UpstreamRateLimiter upstreamRateLimiter, ClientHttpRequestFactory cdnRequestFactory) {
        this.upstreamRateLimiter = upstreamRateLimiter;
        RestClient.Builder builder = RestClient.builder().baseUrl(cdnUrl).requestFactory(cdnRequestFactory);
        // 미설정 시 기존 호출을 유지하고, 설정한 경우에만 CDN으로 Referer를 보낸다.
        if (cdnReferer != null && !cdnReferer.isBlank()) {
            builder.defaultHeader(HttpHeaders.REFERER, cdnReferer.strip());
        }
        this.restClient = builder.build();
        this.uriFactory = new DefaultUriBuilderFactory(cdnUrl);
    }

    /**
     * 경기 상세 정보를 가져온다 (이벤트, 라인업, 스탯, 선수 스탯 포함).
     * API Football /fixtures 엔드포인트는 배열로 응답하지만 ID 단건 조회이므로 response[0]만 반환.
     *
     * @param fixtureId API Football 경기 ID
     * @return response[0] JsonNode. 경기 데이터 없으면 null.
     */
    public JsonNode getFixture(long fixtureId) {
        return getFixture(fixtureId, false);
    }

    public JsonNode getFixture(long fixtureId, boolean refresh) {
        log.info("Fetching fixture id={}", fixtureId);

        // 1. CDN에 GET /fixtures?id={fixtureId} 요청
        JsonNode root = fetchRoot(refresh, "/fixtures?id=" + fixtureId);

        // 2. 응답 자체가 null이면 중단
        if (root == null) return null;

        // 3. "response" 배열 확인 — 결과가 없으면 null 반환
        JsonNode response = root.path("response");
        if (!response.isArray() || response.isEmpty()) return null;

        // 4. 단건 조회이므로 첫 번째 원소만 꺼내서 반환
        return response.get(0);
    }

    /**
     * 해당 경기의 부상/결장 선수 목록을 가져온다.
     * API Football /injuries 엔드포인트는 fixtureId 기준으로 양팀 결장 선수를 배열로 반환.
     *
     * @param fixtureId API Football 경기 ID
     * @return injuries response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getInjuries(long fixtureId) {
        return getInjuries(fixtureId, false);
    }

    public JsonNode getInjuries(long fixtureId, boolean refresh) {
        log.info("Fetching injuries fixtureId={}", fixtureId);
        return fetchArray(refresh, "/injuries?ids=" + fixtureId);
    }

    /** 검색 결과의 paging을 보존하고 HTTP 200에 담긴 원본 오류도 검사한다. */
    public JsonNode searchPlayerProfiles(String query, int page) {
        JsonNode root = query.matches("[0-9]+")
                ? fetchRoot("/players/profiles?player={player}&page={page}", query, page)
                : fetchRoot("/players/profiles?search={search}&page={page}", query, page);
        if (root == null || (!root.path("errors").isMissingNode() && !root.path("errors").isEmpty())
                || !root.path("response").isArray()
                || !root.path("paging").path("current").isIntegralNumber()
                || !root.path("paging").path("total").isIntegralNumber()
                || root.path("paging").path("current").asInt() < 1
                || root.path("paging").path("total").asInt() < 0) {
            throw new ApiException(ErrorCode.UPSTREAM_API_ERROR);
        }
        return root;
    }

    /**
     * 특정 선수의 상세 프로필(풀네임, 국적 등)을 가져온다.
     * CsvUpdater에서 /players/squads만으로는 얻을 수 없는 nationality 등을 보완하는 데 사용.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getPlayerProfile(long playerId) {
        return getPlayerProfile(playerId, false);
    }

    public JsonNode getPlayerProfile(long playerId, boolean refresh) {
        log.info("Fetching player profile playerId={}", playerId);
        return fetchArray(refresh, "/players/profiles?player=" + playerId);
    }

    /**
     * 특정 두 팀 간 최근 상대 전적을 가져온다.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getHeadtoHeadRecord(long homeTeamId, long awayTeamId) {
        log.info("Fetching head-to-head record homeTeamId={}, awayTeamId={}", homeTeamId, awayTeamId);
        return fetchArray("/fixtures/headtohead?h2h=" + homeTeamId + "-" + awayTeamId);
    }

    /** 특정 팀의 최근 6경기 또는 예정 6경기를 조회한다. */
    public JsonNode getTeamFixtures(long teamId, boolean upcoming) {
        JsonNode root = fetchRoot("/fixtures?team=" + teamId + (upcoming ? "&next=6" : "&last=6"));
        // 원본 API는 HTTP 200에도 errors를 담을 수 있으므로 빈 경기 목록과 구분한다.
        if (root == null || (!root.path("errors").isEmpty() && !root.path("errors").isMissingNode())) {
            throw new ApiException(ErrorCode.UPSTREAM_API_ERROR);
        }
        JsonNode response = root.path("response");
        if (!response.isArray()) throw new ApiException(ErrorCode.UPSTREAM_API_ERROR);
        return response;
    }

    // ──────────────────────────────────────────────
    // CsvUpdater 전용 — CSV 초기화 시 사용
    // ──────────────────────────────────────────────

    /**
     * 특정 리그+시즌의 팀 목록을 가져온다. (팀 정보 + 홈구장 정보 포함)
     * CsvUpdater에서 teams.csv / venues.csv 초기화에 사용.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getTeams(int leagueId, int season) {
        log.info("Fetching teams leagueId={} season={}", leagueId, season);
        return fetchArray("/teams?league=" + leagueId + "&season=" + season);
    }

    /**
     * 특정 팀 단건 정보를 가져온다. (팀 이름 + 홈구장 정보 포함)
     * CsvUpdater Mode.TEAM 에서 teams.csv / venues.csv 업데이트에 사용.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getTeam(long teamId) {
        log.info("Fetching team teamId={}", teamId);
        return fetchArray("/teams?id=" + teamId);
    }

    /**
     * 특정 팀의 현재 스쿼드(선수 목록)를 가져온다.
     * CsvUpdater에서 players.csv 초기화에 사용.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getPlayerSquad(long teamId) {
        return getPlayerSquad(teamId, false);
    }

    public JsonNode getPlayerSquad(long teamId, boolean refresh) {
        log.info("Fetching squad teamId={}", teamId);
        return fetchArray(refresh, "/players/squads?team=" + teamId);
    }

    /**
     * 특정 선수의 상세 스탯을 가져온다.
     * CsvUpdater에서 /players/squads만으로는 얻을 수 없는 nationality 등을 보완하는 데 사용.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getPlayerStats(long playerId, int season) {
        log.info("Fetching player stats playerId={}, season={}", playerId, season);
        return fetchArray("/players?id=" + playerId + "&season=" + season);
    }

    /**
     * 특정 리그의 이름을 가져온다.
     * CsvUpdater에서 미리스트 리그 ID 입력 시 이름 확인에 사용.
     *
     * @return 리그 이름 문자열. 응답 없으면 null.
     */
    public String getLeagueName(int leagueId) {
        log.info("Fetching league name leagueId={}", leagueId);
        JsonNode arr = fetchArray("/leagues?id=" + leagueId);
        if (arr == null || arr.isEmpty()) return null;
        return arr.get(0).path("league").path("name").asText(null);
    }

    /**
     * 특정 팀의 현재 감독 정보를 가져온다.
     * CsvUpdater에서 coaches.csv 초기화에 사용.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getCoach(long teamId) {
        log.info("Fetching coach teamId={}", teamId);
        return fetchArray("/coachs?team=" + teamId);
    }

    /**
     * 특정 감독 ID의 상세 정보를 가져온다.
     * CsvUpdater 개별 감독 갱신(Mode.COACHES)에서 사용.
     *
     * @return response 배열 JsonNode. 응답 없으면 null.
     */
    public JsonNode getCoachById(long coachId) {
        log.info("Fetching coach coachId={}", coachId);
        return fetchArray("/coachs?id=" + coachId);
    }

    // ──────────────────────────────────────────────
    // 공통 헬퍼
    // ──────────────────────────────────────────────

    /**
     * CDN에 GET 요청을 보내고 "response" 배열을 반환하는 공통 헬퍼.
     * 응답이 null이거나 "response"가 배열이 아니면 null 반환.
     */
    private JsonNode fetchArray(String path) {
        return fetchArray(false, path);
    }

    private JsonNode fetchArray(boolean refresh, String path) {
        JsonNode root = fetchRoot(refresh, path);
        if (root == null) return null;
        JsonNode response = root.path("response");
        return response.isArray() ? response : null;
    }

    /**
     * CDN(→ API Football)에 GET 요청을 보내고 루트 JsonNode를 반환하는 공통 헬퍼.
     *
     * API Football이 자체 오류로 4xx/5xx를 내려줄 때(예: 응답 본문에 "errors":{"bug":"This is on
     * our side..."}) RestClient가 기본적으로 RestClientResponseException을 던지는데, 이걸 그대로
     * 흘려보내면 GlobalExceptionAdvice의 catch-all(Exception)에 걸려 "서버 내부에 오류 발생"이라는
     * 부정확한 500 메시지로 로그가 ERROR 레벨에 찍히고 프론트에도 우리 쪽 버그처럼 보이게 된다.
     * 여기서 잡아서 업스트림 문제임을 명확히 하는 ApiException(UPSTREAM_API_ERROR, 502)로 변환한다.
     *
     * 성공했을 때도 완료 로그(상태 대신 소요시간)를 남긴다 — 기존엔 호출 시작 로그만 있고 실패
     * 시 WARN만 있어서, 정상적으로 끝난 호출이 얼마나 걸렸는지 알 방법이 없었다. 이 로그와
     * RequestLoggingFilter의 요청 완료 로그가 같은 requestId(MDC)를 공유하므로, 전체 요청 시간
     * 중 upstream 대기 시간이 얼마인지 로그만으로 구분할 수 있다. 자세한 설계는 docs/logging.md.
     */
    private JsonNode fetchRoot(String path, Object... uriVariables) {
        return fetchRoot(false, path, uriVariables);
    }

    private JsonNode fetchRoot(boolean refresh, String path, Object... uriVariables) {
        try {
            return responseCache.get(uriFactory.expand(path, uriVariables), () -> {
                // 이 콜백은 캐시 미적중 또는 명시적 강제 새로고침에서만 실행된다.
                // acquire를 responseCache.get 앞에 두면 캐시 적중·동시 대기자까지 차감하므로 안 된다.
                // HTTP 시도 직전에 승인하고, 뒤에서 네트워크가 실패해도 이미 쓴 토큰은 유지한다.
                // BunnyCDN의 내부 캐시 적중 여부까지 판단하는 것은 아니며, 백엔드→CDN 시도를 센다.
                upstreamRateLimiter.acquire();
                long startedAt = System.nanoTime();
                var response = restClient.get()
                        .uri(path, uriVariables)
                        .retrieve()
                        .toEntity(JsonNode.class);
                log.info("Upstream call completed path={} durationMs={}",
                        path, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
                MojibakeRepair.repairTree(response.getBody());
                return response;
            }, refresh);
        } catch (RestClientResponseException e) {
            log.warn("API Football upstream error: status={}, path={}, body={}",
                    e.getStatusCode().value(), path, e.getResponseBodyAsString());
            throw new ApiException(e.getStatusCode().value() == 504
                    ? ErrorCode.UPSTREAM_TIMEOUT : ErrorCode.UPSTREAM_API_ERROR);
        } catch (RestClientException e) {
            // 응답 본문을 읽다가 시간 초과가 발생해도 같은 CDN 타임아웃으로 처리한다.
            if (e.contains(SocketTimeoutException.class)) {
                log.warn("CDN request timed out: path={}, cause={}", path, e.getMostSpecificCause().getMessage());
                throw new ApiException(ErrorCode.UPSTREAM_TIMEOUT);
            }
            throw e;
        }
    }
}
