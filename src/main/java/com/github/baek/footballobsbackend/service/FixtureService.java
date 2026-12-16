package com.github.baek.footballobsbackend.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.baek.footballobsbackend.client.ApiFootballClient;
import com.github.baek.footballobsbackend.dto.fixtures.FixtureResponseDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.EventDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.InjuryDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.Layer2.CoachDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.Layer2.PlayerDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.LineupDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.MatchInfoDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.PlayerStatsDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.PreviousFixtureDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.TeamStatsDto;
import com.github.baek.footballobsbackend.error.ApiException;
import static com.github.baek.footballobsbackend.error.ErrorCode.FIXTURE_NOT_FOUND;
import com.github.baek.footballobsbackend.util.CsvLoader;
import com.github.baek.footballobsbackend.util.KoResolver;
import com.github.baek.footballobsbackend.util.KoResolver.ResolvedName;
import com.github.baek.footballobsbackend.util.PersonNameFormatter;

import lombok.extern.slf4j.Slf4j;

/**
 * API Football에서 받아온 JsonNode를 프론트가 쓰기 좋은 DTO로 조립하는 서비스.
 *
 * [전체 흐름]
 * 1. ApiFootballClient → JsonNode (BunnyCDN 경유 API 호출)
 * 2. CsvLoader → 한글 이름/커스텀 로고 조회
 * 3. JsonNode + CSV 데이터 합쳐서 FixtureResponseDto 조립
 *
 * [한글 이름 처리 원칙]
 * CSV에 한글 이름이 있으면 사용, 없으면 API 영문 이름 그대로 사용.
 * 없는 경우 Render 로그에 [KO_NAME_NEEDED] / [LOGO_NEEDED] 로 기록 → CSV 업데이트 후 재배포.
 *
 * [미디어 URL 처리 원칙]
 * API Football 미디어 URL(https://media.api-sports.io/...)을
 * 자체 Media CDN URL로 치환해서 내려줌 (CORS + 캐시 이점).
 */
@Slf4j
@Service
public class FixtureService {

    private static final int UNKNOWN_POSITION_ORDER = 4;

    private final ApiFootballClient apiClient;
    private final CsvLoader csvLoader;
    private final KoResolver koResolver;

    private final PreviousLineupLookup previousLineups;

    public FixtureService(ApiFootballClient apiClient, CsvLoader csvLoader, KoResolver koResolver) {
        this.apiClient = apiClient;
        this.csvLoader = csvLoader;
        this.koResolver = koResolver;
        this.previousLineups = new PreviousLineupLookup(apiClient);
    }

    // ──────────────────────────────────────────────
    // Public API
    // ──────────────────────────────────────────────

    /**
     * 경기 ID 하나로 프론트에 필요한 모든 데이터를 한 번에 조립해서 반환.
     * 내부적으로 API Football /fixtures + /injuries 두 엔드포인트를 호출함.
     *
     * @param fixtureId API Football 경기 ID
     * @return 조립된 FixtureResponseDto.
     * @throws ApiException 경기 데이터가 없으면 FIXTURE_NOT_FOUND.
     */
    public FixtureResponseDto getFixture(long fixtureId) {
        return getFixture(fixtureId, false);
    }

    /**
     * 현재 경기 상세를 기준으로 부상, 명단, 경기 기록을 조합한다.
     * 강제 갱신은 현재 경기뿐 아니라 응답에 필요한 선수 정보와 직전 경기 조회에도 전달한다.
     * 지난 경기 기록은 해당 팀의 명단 아래에만 담아 현재 경기의 이벤트 집계에서 분리한다.
     *
     * @param fixtureId 이번에 화면에서 열어 본 경기의 ID
     * @param refresh 일반 조회는 {@code false}로 유효한 캐시를 사용한다. 수동 새로고침은 {@code true}로
     *     경기 상세, 결장자 정보와 필요한 보충 조회까지 갱신한다. 공식 선발이 있으면 직전 경기를 찾지 않는다.
     */
    public FixtureResponseDto getFixture(long fixtureId, boolean refresh) {
        // DEBUG 시작/종료 로그. 평소엔 root(INFO)에 가려 안 보이고, 특정 요청을 더 깊게
        // 파봐야 할 때만 application.yaml의 com.github.baek.footballobsbackend.service를
        // DEBUG로 잠깐 올려서 확인한다 — 자세한 설계는 docs/logging.md.
        log.debug("getFixture start fixtureId={}", fixtureId);
        // 경기 한 건의 응답을 조립하는 순서
        //
        // 1. data는 요청받은 경기의 원본이다. 스코어·팀 통계·이벤트는 끝까지 이 경기에서 읽는다.
        // 2. 부상자 API는 두 팀을 함께 돌려주므로 한 번 조립한 뒤 홈과 원정으로 나눈다.
        // 3. 선발은 팀별로 출처를 결정한다. 홈은 공식 명단, 원정은 직전 경기 명단인 상태도 정상이다.
        // 4. 실제로 노출할 선발과 벤치가 정해진 뒤에야 두 팀을 통틀어 이니셜 충돌을 검사할 수 있다.
        // 5. 지난 경기 기록은 해당 팀의 previousFixture 안에만 담는다. 최상위 events에 합치면
        //    직전 경기 득점이 오늘의 득점인 것처럼 이벤트 패널에 나타날 수 있다.
        //
        // 예를 들어 원정의 벤치가 먼저 도착하면 3단계에서 지난 선발과 오늘의 벤치를 조합한다.
        // 이때 4단계에서 지난 벤치까지 세면 화면에 없는 동명이인 때문에 두 글자 이니셜이 남는다.
        long startedAt = System.nanoTime();

        // 1. BunnyCDN 경유 API Football /fixtures 호출 → response[0] JsonNode
        JsonNode data = refresh ? apiClient.getFixture(fixtureId, true) : apiClient.getFixture(fixtureId);
        if (data == null) {
            log.debug("getFixture done fixtureId={} found=false durationMs={}",
                    fixtureId, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            throw new ApiException(FIXTURE_NOT_FOUND);
        }

        // 2. 홈/원정 팀 ID 추출 (이후 여러 메서드에서 side 구분에 사용)
        long homeTeamId = data.path("teams").path("home").path("id").asLong();
        long awayTeamId = data.path("teams").path("away").path("id").asLong();

        // 3. 부상/결장 전체 목록 먼저 조립 후 홈/원정으로 분리 (InjuryDto.teamId 기준)
        List<InjuryDto> allInjuries = buildInjuries(fixtureId, homeTeamId, awayTeamId, refresh);
        List<InjuryDto> homeInjuries = allInjuries.stream()
                .filter(i -> i.getTeamId() == homeTeamId)
                .toList();
        List<InjuryDto> awayInjuries = allInjuries.stream()
                .filter(i -> i.getTeamId() != homeTeamId)
                .toList();

        // 이름을 줄이기 전에 양 팀에서 실제로 표시할 선발과 벤치를 확정한다.
        var home = selectLineup(data, fixtureId, homeTeamId, refresh);
        var away = selectLineup(data, fixtureId, awayTeamId, refresh);
        Map<Long, String> initialShrinkOverrides = lineupInitials(home, away);
        LineupDto homeLineup = resolveLineup(home, homeTeamId, initialShrinkOverrides);
        LineupDto awayLineup = resolveLineup(away, homeTeamId, initialShrinkOverrides);

        // 4. 각 섹션별로 DTO 조립 후 한 번에 반환
        FixtureResponseDto result = FixtureResponseDto.builder()
                .matchInfo(buildMatchInfo(data, homeTeamId, awayTeamId))        // 경기 기본 정보
                .events(buildEvents(data.path("events"), homeTeamId, initialShrinkOverrides))            // 골/카드/교체 이벤트
                .teamStats(buildTeamStats(data.path("statistics"), homeTeamId))  // 팀 스탯
                .homeLineup(homeLineup)
                .awayLineup(awayLineup)
                .playerStats(buildPlayerStats(data.path("players"), homeTeamId, initialShrinkOverrides)) // 선수 개인 스탯
                .homeInjuries(homeInjuries)                                      // 홈팀 부상/결장
                .awayInjuries(awayInjuries)                                      // 원정팀 부상/결장
                .build();

        log.debug("getFixture done fixtureId={} found=true events={} playerStats={} durationMs={}",
                fixtureId, result.getEvents().size(), result.getPlayerStats().size(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
        return result;
    }

    // ──────────────────────────────────────────────
    // injuries
    // ──────────────────────────────────────────────

    /**
     * 홈/원정 스쿼드에서 playerId → 등번호 맵을 만든다.
     * /players/squads는 팀 단위 호출 한 번으로 스쿼드 전원의 등번호를 받아올 수 있어서,
     * 부상 선수 수만큼 /players/profiles를 개별 호출하던 것보다 훨씬 적은 API 호출로 끝난다.
     * 두 팀 다 해봐야 2회 호출이고, 스쿼드 구성은 자주 안 바뀌어 BunnyCDN players 캐시(24시간)
     * 재사용률도 개별 선수 프로필보다 높다(같은 팀이 다른 경기에서도 재사용됨).
     *
     * @param homeTeamId 현재 경기의 홈팀 ID
     * @param awayTeamId 현재 경기의 원정팀 ID
     * @param refresh {@code true}면 두 팀의 스쿼드를 CDN에 다시 요청한다. {@code false}면 팀별로 캐시가 없을 때만 요청한다.
     */
    private Map<Long, Integer> buildSquadNumberMap(long homeTeamId, long awayTeamId, boolean refresh) {
        // 결장자 한 명마다 팀 명단 전체를 검색하지 않도록 팀별 응답을 선수 ID로 다시 색인한다.
        // 등번호는 같은 팀에서도 시즌에 따라 달라질 수 있으므로 이 조회에서 얻은 값만 사용한다.
        // 등번호 0과 미제공(null)을 구분해야 뒤에서 프로필을 더 읽을지 결정할 수 있다.
        Map<Long, Integer> numberByPlayerId = new HashMap<>();
        for (long teamId : new long[]{homeTeamId, awayTeamId}) {
            JsonNode squadResp = refresh ? apiClient.getPlayerSquad(teamId, true) : apiClient.getPlayerSquad(teamId);
            if (squadResp == null || !squadResp.isArray() || squadResp.isEmpty()) continue;
            for (JsonNode player : squadResp.get(0).path("players")) {
                long playerId = player.path("id").asLong();
                Integer number = nullableInt(player.path("number"));
                if (playerId > 0 && number != null) {
                    numberByPlayerId.put(playerId, number);
                }
            }
        }
        return numberByPlayerId;
    }

    /**
     * injuries 응답에는 선수 풀네임/등번호가 비어 있을 수 있어 필요할 때 보완한다.
     * 등번호는 우선 스쿼드 맵(knownNumber)에서 찾고, 이름은 CSV를 우선 사용 — 둘 다 이미
     * 확보됐으면 /players/profiles를 아예 호출하지 않는다. 스쿼드에도 없는 신규 이적생 등
     * 드문 경우에만 profile API로 폴백한다.
     *
     * @param playerId 결장자 목록의 선수 ID
     * @param apiName 프로필에서도 이름을 얻지 못했을 때 사용할 결장자 목록의 원문 이름
     * @param playerNameKoLong 이미 찾은 전체 이름. {@code null}이면 CSV에서 먼저 찾는다.
     * @param knownNumber 스쿼드에서 얻은 등번호. 미제공은 {@code null}이고 0은 실제 번호로 취급한다.
     * @param refresh 프로필이 필요한 경우에만 적용한다. {@code true}면 다시 요청하고 {@code false}면 캐시를 허용한다.
     *     이름과 등번호가 모두 있으면 어느 경우에도 프로필을 요청하지 않는다.
     */
    private InjuryPlayerExtra fetchInjuryPlayerExtra(long playerId, String apiName, String playerNameKoLong, Integer knownNumber, boolean refresh) {
        // 결장자 보강에는 서로 독립적인 두 질문이 있다.
        //   전체 이름을 이미 한글 명단이나 영문 CSV에서 얻었는가?
        //   등번호를 팀 명단에서 얻었는가?
        // 둘 다 있으면 프로필 요청은 0회, 어느 쪽이든 부족하면 한 번 읽어 빈 칸만 채운다.
        // 예를 들어 등번호 때문에 프로필을 읽어도 이미 결정된 한글 이름은 바뀌지 않는다.
        String longName = playerNameKoLong;
        boolean needsNameFromProfile = false;
        if (longName == null) {
            String csvLong = csvLoader.getPlayerNameLong(playerId);
            if (csvLong != null) {
                longName = csvLong;
            } else {
                needsNameFromProfile = true;
            }
        }

        Integer number = knownNumber;
        boolean needsNumberFromProfile = (number == null);

        if (!needsNameFromProfile && !needsNumberFromProfile) {
            return new InjuryPlayerExtra(longName, number);
        }

        JsonNode playerProfileResponse = refresh ? apiClient.getPlayerProfile(playerId, true) : apiClient.getPlayerProfile(playerId);
        JsonNode playerNode = (playerProfileResponse != null && playerProfileResponse.isArray() && !playerProfileResponse.isEmpty())
                ? playerProfileResponse.get(0).path("player")
                : null;

        if (needsNameFromProfile) {
            longName = buildApiPlayerLongName(playerNode, apiName);
        }
        if (needsNumberFromProfile) {
            number = playerNode == null ? null : nullableInt(playerNode.path("number"));
        }
        return new InjuryPlayerExtra(longName, number);
    }

    /**
     * player profile의 firstname/lastname/nationality만으로 풀네임을 만든다.
     * 이름 순서는 CSV 생성 시 사용하는 formatter 규칙과 동일하게 맞춘다.
     *
     * @param playerNode 프로필의 player 객체. 프로필 응답이 없으면 {@code null}일 수 있다.
     * @param apiName 프로필에서 이름을 만들 수 없을 때 쓸 결장자 목록의 원문 이름
     */
    private String buildApiPlayerLongName(JsonNode playerNode, String apiName) {
        if (playerNode != null) {
            String firstName = playerNode.path("firstname").asText(null);
            String lastName = playerNode.path("lastname").asText(null);
            String nationality = playerNode.path("nationality").asText(null);
            // 이름과 성이 따로 있으면 국적에 맞춰 순서를 정할 수 있다. 조합할 재료가 없을 때만
            // 프로필의 표시 이름, 처음 결장자 목록에 있던 이름 순으로 되돌아간다.
            String fullName = PersonNameFormatter.buildLongName(firstName, lastName, nationality);
            if (!fullName.isBlank()) return fullName;

            String apiFullName = playerNode.path("name").asText(null);
            if (apiFullName != null && !apiFullName.isBlank()) return apiFullName;
        }
        return (apiName == null || apiName.isBlank()) ? null : apiName;
    }

    /**
     * 해당 경기의 부상/결장 선수 목록을 조립.
     * API Football /injuries는 양팀 결장 선수를 하나의 배열로 반환함.
     *
     * @param fixtureId 이번에 화면에서 열어 본 경기의 ID
     * @param homeTeamId 현재 경기의 홈팀 ID
     * @param awayTeamId 현재 경기의 원정팀 ID
     * @param refresh {@code true}면 결장 명단과 필요한 스쿼드·프로필을 다시 요청하고 {@code false}면 캐시를 허용한다.
     *     한 응답 안에서 중복된 선수의 보충 정보는 두 경우 모두 한 번만 구한다.
     */
    private List<InjuryDto> buildInjuries(long fixtureId, long homeTeamId, long awayTeamId, boolean refresh) {
        // 1. BunnyCDN 경유 API Football /injuries 호출
        JsonNode response = refresh ? apiClient.getInjuries(fixtureId, true) : apiClient.getInjuries(fixtureId);
        if (response == null || !response.isArray()) return List.of();

        // 1-1. 등번호는 개별 선수 profile API 대신 팀 스쿼드 API(2회 호출)로 한 번에 확보
        Map<Long, Integer> squadNumberByPlayerId = buildSquadNumberMap(homeTeamId, awayTeamId, refresh);

        List<InjuryDto> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<Long> loggedPlayerIds = new HashSet<>();
        Map<Long, InjuryPlayerExtra> playerExtraCache = new HashMap<>();

        for (JsonNode item : response) {
            JsonNode player = item.path("player");
            JsonNode team = item.path("team");

            // 2. 중복 제거에 필요한 기본 값 먼저 추출
            long playerId = player.path("id").asLong();
            long teamId = team.path("id").asLong();
            String injuryType = player.path("type").asText();
            String injuryReason = player.path("reason").asText();

            // 3. API가 동일 부상 항목을 중복 반환하는 경우가 있어 복합키로 한 번만 반영
            String dedupeKey = teamId + "|" + playerId + "|" + injuryType + "|" + injuryReason;
            if (!seen.add(dedupeKey)) {
                continue;
            }

            // 4. 선수 이름/풀네임/등번호 추출
            String apiName = player.path("name").asText();
            String playerNameKo = csvLoader.getPlayerNameKo(playerId);
            String playerNameKoLong = csvLoader.getPlayerNameKoLong(playerId);

            // fixture 응답 전용 이름 fallback:
            // ko_short -> csv short -> API full name short화 순으로 처리하고,
            // short화가 실제로 일어났을 때만 longName에 원문 풀네임을 채운다.
            ResolvedName resolvedPlayerName = koResolver.resolvePlayerName(playerId, apiName);

            printMissedPlayerLog(loggedPlayerIds, playerId, playerNameKoLong, apiName, playerNameKo);

            InjuryPlayerExtra playerExtra = playerExtraCache.computeIfAbsent(
                    playerId,
                    // injuries API에는 등번호나 풀네임이 비어 있을 수 있어 보완한다 — 등번호는
                    // 스쿼드 맵 우선, 이름은 CSV 우선. 둘 다 있으면 profile API는 호출 안 함.
                    id -> fetchInjuryPlayerExtra(id, apiName, resolvedPlayerName.longName(), squadNumberByPlayerId.get(id), refresh)
            );

            String teamApiName = team.path("name").asText();

            // 5. 선수 사진 URL을 Media CDN URL로 치환 후 DTO 조립
            result.add(InjuryDto.builder()
                    .playerId(playerId)
                    .playerName(resolvedPlayerName.displayName())
                    .playerNameKoLong(playerExtra.playerNameKoLong())
                    .playerPhotoUrl(koResolver.toMediaCdnUrl(player.path("photo").asText()))
                    .number(playerExtra.number())
                    .type(injuryType)     // ex. "Missing Fixture"
                    .reason(injuryReason) // ex. "Knee Injury"
                    .teamId(teamId)
                    .teamName(koResolver.resolveTeamName(teamId, teamApiName))
                    .teamLogo(koResolver.toMediaCdnUrl(team.path("logo").asText()))
                    .build());
        }
        return result;
    }

    // ──────────────────────────────────────────────
    // matchInfo
    // ──────────────────────────────────────────────

    /**
     * 경기 기본 정보(경기 상태, 점수, 팀 정보, 심판)를 MatchInfoDto로 조립.
     * 팀 색상은 lineups 섹션에서 추출하고, 로고는 logos.csv 우선 사용.
     *
     * @param data 현재 경기 상세 한 건. 직전 경기의 명단과 통계를 섞기 전 원본이다.
     * @param homeTeamId 현재 경기의 홈팀 ID
     * @param awayTeamId 현재 경기의 원정팀 ID
     */
    private MatchInfoDto buildMatchInfo(JsonNode data, long homeTeamId, long awayTeamId) {
        // 1. 자주 쓰는 최상위 노드 미리 꺼내기
        JsonNode fixture = data.path("fixture");
        JsonNode teams = data.path("teams");
        JsonNode goals = data.path("goals");
        JsonNode score = data.path("score");
        JsonNode status = fixture.path("status");
        JsonNode league = data.path("league");

        // 2. 리그 정보 파싱 — leagues.csv 한글 이름/커스텀 로고 우선 사용
        long leagueId = league.path("id").asLong();
        String leagueApiName = league.path("name").asText();
        String leagueRound = league.path("round").asText();
        long leagueSeason = league.path("season").asLong();
        String kickoffAt = fixture.path("date").asText();

        String leagueName = koResolver.resolveLeagueName(leagueId, leagueApiName);
        String leagueLogoUrl = koResolver.resolveLeagueLogoUrl((int) leagueId, league.path("logo").asText());

        // 3. 경기 상태 파싱 (API short status → 내부 status 코드로 변환)
        String shortStatus = status.path("short").asText();
        int elapsed = status.path("elapsed").asInt();
        // extra는 없을 수 있어서 null 허용
        JsonNode extraNode = status.path("extra");
        Integer extra = extraNode.isNull() ? null : extraNode.asInt();

        // 4. 페널티 슛아웃 점수 추출 — score.penalty가 null인 경기(정규/연장 종료)는 null
        //    연장전 점수(score.extratime)는 goals.home/away에 이미 합산되어 있으므로 별도 추출 불필요
        //    API 응답: score.penalty = { home: 4, away: 1 } 또는 { home: null, away: null }
        JsonNode penaltyNode = score.path("penalty");
        Integer homePenaltyScore = penaltyNode.path("home").isNull() ? null : penaltyNode.path("home").asInt();
        Integer awayPenaltyScore = penaltyNode.path("away").isNull() ? null : penaltyNode.path("away").asInt();

        JsonNode homeTeam = teams.path("home");
        JsonNode awayTeam = teams.path("away");

        // 5. 팀 이름 한글화 — teams.csv에 없으면 API 영문 이름 사용 + 로그
        String homeApiName = homeTeam.path("name").asText();
        String awayApiName = awayTeam.path("name").asText();
        // 단축명: ko_name_short → ko_name → API 영문 이름 순으로 fallback
        String homeDisplayShort = koResolver.resolveTeamNameShort(homeTeamId, homeApiName);
        String awayDisplayShort = koResolver.resolveTeamNameShort(awayTeamId, awayApiName);

        // 6. 팀 색상 추출 — lineups[].team.colors.player 에서 홈/원정 각각 꺼냄
        JsonNode[] colors = extractTeamColors(data.path("lineups"), homeTeamId, awayTeamId);
        JsonNode homeColors = colors[0];
        JsonNode awayColors = colors[1];

        // 6-1. 팀별 색깔 검증
        TeamColors homeTeamColors = resolveTeamColors(homeColors);
        String homePrimaryColor = homeTeamColors.primary();
        String homeNumberColor = homeTeamColors.number();
        TeamColors awayTeamColors = resolveTeamColors(awayColors);
        String awayPrimaryColor = awayTeamColors.primary();
        String awayNumberColor = awayTeamColors.number();

        // 6-2. CSV 컬러 override — 위 모든 로직 후에도 null이 남아있는 컬럼만 보완
        //      (연령대별/여자부 대표팀)의 경우 teamId로 못 찾으면 apiName의 연령대 접미사를 뗀 기준 팀의 override를 대신 씀
        String[] homeColorOverride = csvLoader.getTeamColorOverride(homeTeamId, homeApiName);
        if (homeColorOverride != null) {
            if (homePrimaryColor == null && homeColorOverride[0] != null) homePrimaryColor = homeColorOverride[0];
            if (homeNumberColor  == null && homeColorOverride[1] != null) homeNumberColor  = homeColorOverride[1];
        }
        String[] awayColorOverride = csvLoader.getTeamColorOverride(awayTeamId, awayApiName);
        if (awayColorOverride != null) {
            if (awayPrimaryColor == null && awayColorOverride[0] != null) awayPrimaryColor = awayColorOverride[0];
            if (awayNumberColor  == null && awayColorOverride[1] != null) awayNumberColor  = awayColorOverride[1];
        }


        // 7. 심판 이름 파싱 — "Anthony Taylor, England" 형식에서 이름/국적 분리 후 표시용 문자열 조립
        //    한글 이름이 있으면 "앤서니 테일러 (England)", 없으면 "Anthony Taylor (England)"
        String refereeStr = fixture.path("referee").asText(null);
        String refereeName = koResolver.buildRefereeName(refereeStr);

        // 8. 경기장 이름/도시 한글화
        JsonNode venueNode = fixture.path("venue");
        String venueName = koResolver.resolveVenueName(venueNode);
        String venueCity = koResolver.resolveVenueCity(venueNode);

        // 9. DTO 조립
        return MatchInfoDto.builder()
                .fixtureId(fixture.path("id").asLong())
                .status(mapStatus(shortStatus, elapsed))
                .elapsed(elapsed)
                .extra(extra)
                .homeTeamId(homeTeamId)
                .homeTeamName(koResolver.resolveTeamName(homeTeamId, homeApiName))
                .homeTeamNameShort(homeDisplayShort)
                .homeTeamLogo(koResolver.resolveLogoUrl(homeTeamId, homeTeam.path("logo").asText(), homeApiName))
                .homeTeamFaUrl(csvLoader.getFaUrl(homeTeamId, homeApiName))  // 클럽팀이면 null
                .homeScore(goals.path("home").asInt())              // 정규+연장 득점 합계 (goals 필드)
                .homePenaltyScore(homePenaltyScore)                 // 페널티 슛아웃 점수, 비해당 경기는 null
                .homePrimaryColor(homePrimaryColor)   // 유니폼 바탕색
                .homeNumberColor(homeNumberColor)     // 등번호 색
                .awayTeamId(awayTeamId)
                .awayTeamName(koResolver.resolveTeamName(awayTeamId, awayApiName))
                .awayTeamNameShort(awayDisplayShort)
                .awayTeamLogo(koResolver.resolveLogoUrl(awayTeamId, awayTeam.path("logo").asText(), awayApiName))
                .awayTeamFaUrl(csvLoader.getFaUrl(awayTeamId, awayApiName))
                .awayScore(goals.path("away").asInt())              // 정규+연장 득점 합계 (goals 필드)
                .awayPenaltyScore(awayPenaltyScore)                 // 페널티 슛아웃 점수, 비해당 경기는 null
                .awayPrimaryColor(awayPrimaryColor)
                .awayNumberColor(awayNumberColor)
                .refereeName(refereeName)
                .venueName(venueName)
                .venueCity(venueCity)
                .leagueName(leagueName)
                .leagueRound(leagueRound)
                .leagueId(leagueId)
                .season(leagueSeason)
                .kickoffAt(kickoffAt)
                .leagueLogoUrl(leagueLogoUrl)
                .build();
    }

    /**
     * lineups 배열에서 홈/원정 팀의 유니폼 색상(player 컬러) JsonNode를 추출.
     * lineups[].team.colors.player 경로에 { primary, number, border } 필드가 있음.
     *
     * @param lineups 현재 경기의 lineups 배열. 순서가 바뀌거나 한 팀만 들어올 수 있다.
     * @param homeTeamId 현재 경기의 홈팀 ID
     * @param awayTeamId 현재 경기의 원정팀 ID
     * @return [homeColors, awayColors] — 라인업이 아직 없는 경기(NS 등)면 null이 들어올 수 있음
     */
    private JsonNode[] extractTeamColors(JsonNode lineups, long homeTeamId, long awayTeamId) {
        // 원본 lineups의 순서는 홈·원정 순서를 보장하지 않는다. 색도 선수와 마찬가지로
        // 팀 ID를 대조한다. 여기서 읽는 유니폼 색은 현재 경기 기준이므로 지난 명단과 독립적이다.
        JsonNode homeColors = null;
        JsonNode awayColors = null;

        if (lineups.isArray()) {
            for (JsonNode lu : lineups) {
                // 각 lineup entry의 팀 ID로 홈/원정 구분
                long id = lu.path("team").path("id").asLong();
                JsonNode playerColors = lu.path("team").path("colors").path("player");
                if (id == homeTeamId) homeColors = playerColors;
                else if (id == awayTeamId) awayColors = playerColors;
            }
        }
        return new JsonNode[]{homeColors, awayColors};
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // [팀 유니폼 색상 보정 흐름] API player 색상 → 응답 DTO primary/number
    //
    // 배경:
    //   API-Football의 lineups[].team.colors.player는 primary/number/border 중 일부를
    //   null로 줄 수 있다. 프론트 스코어보드는 primary를 배경색, number를 글자색으로
    //   바로 쓰므로, 백엔드에서 최대한 대비가 나는 primary/number 쌍으로 정리해서 내려준다.
    //
    // 1단계 — 원본 색상 정규화 (colorOf)
    //   missing/null/blank 값을 모두 null로 통일한다.
    //
    // 2단계 — number 후보 선택 (resolveNumberColor)
    //   number가 있고 primary와 WCAG 명도 대비가 3:1 이상이면 number를 쓴다.
    //   대비가 부족하면(또는 number가 없으면) border를 다음 후보로 검사 — border도 3:1 이상일 때만 쓴다.
    //   RGB 유클리드 거리가 아니라 명도 대비를 보는 이유: 색상(hue)이 달라도 둘 다 밝은/어두운 톤이면
    //   실제로는 잘 안 보이는데 유클리드 거리만으로는 "충분히 다르다"고 오판하는 경우가 있었다
    //   (예: 옅은 크림색 배경 + 밝은 회색 번호 — hue는 다르지만 명도가 비슷해 가독성이 나쁨).
    //   number/border 둘 다 없거나 대비 부족이면, 검정/흰색 중 대비가 더 좋은 쪽으로 대체하고,
    //   그것도 기준 미달이면(중간 톤 회색 primary 등 드문 경우) primary의 보색으로 최종 대체한다.
    //
    // 3단계 — 최종 누락값 보완 (resolveTeamColors)
    //   primary 없음 + number 후보 있음: number를 primary로 올리고 number는 그 보색으로 설정.
    //   primary 있음 + number 후보 없음: 이 경우는 2단계에서 이미 검정/흰색/보색으로 채워지므로
    //     정상 흐름에서는 발생하지 않지만, primary가 깨진 hex 형식이라 2단계가 null을 반환한
    //     방어적 케이스에 한해 여기서도 보색으로 보완한다.
    //   둘 다 없음: 둘 다 null 유지.
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * colors JsonNode에서 특정 색상 값(hex 문자열)을 꺼냄.
     * colors 자체가 null이거나 key가 없으면 null 반환.
     *
     * @param colors 팀 유니폼 색상 객체. 자료가 없으면 {@code null}일 수 있다.
     * @param key 읽을 색상 필드. primary는 배경, number는 등번호, border는 테두리 색이다.
     */
    private String colorOf(JsonNode colors, String key) {
        if (colors == null || colors.isMissingNode()) return null;
        JsonNode n = colors.path(key);
        if (n.isNull() || n.isMissingNode()) return null;
        String value = n.asText(null);
        return (value == null || value.isBlank()) ? null : value;
    }

    private TeamColors resolveTeamColors(JsonNode colors) {
        // primary는 배경, number는 그 위에 찍을 글자다. 같은 색 조합을 받으면 등번호가 사라진다.
        // 배경이 있으면 먼저 글자 후보를 검증한다. 배경이 없고 다른 색 하나만 남았다면 그 색을
        // 팀을 나타내는 배경으로 올린 뒤 보색을 만든다. 둘 다 없을 때는 임의의 팀 색을 만들지 않는다.
        String primary = colorOf(colors, "primary");
        String number = resolveNumberColor(primary, colorOf(colors, "number"), colorOf(colors, "border"));

        if (primary == null && number != null) {
            return new TeamColors(number, complementColor(number));
        }

        if (primary != null && number == null) {
            return new TeamColors(primary, complementColor(primary));
        }

        return new TeamColors(primary, number);
    }

    // primary와 number의 대비가 부족하면 border를 검사한다. border도 부족하면 검정/흰색 중 대비가
    // 더 좋은 색을 시도하고, 그마저 기준 미달이면(중간 톤 primary 등) 보색으로 대체한다.
    // primary가 없으면(대비를 판단할 기준이 없음) 후보를 그대로 다음 단계(resolveTeamColors)로 넘긴다.
    /**
     * 유니폼 배경 위에서 등번호가 구분되도록 글자 색을 고른다.
     *
     * @param primary 대비를 평가할 유니폼 배경색. 미제공이면 후보 색 자체를 우선한다.
     * @param number API에서 받은 등번호 색. 배경과 충분히 구분되면 그대로 사용한다.
     * @param border 원래 등번호 색을 쓸 수 없을 때 두 번째로 검토할 테두리 색
     */
    private String resolveNumberColor(String primary, String number, String border) {
        if (primary == null) {
            if (number != null) return number;
            if (border != null) return border;
            return null;
        }
        // 원래 등번호 색이 기준을 넘으면 더 강한 흑백 대비가 가능해도 그대로 사용한다.
        // 예를 들어 흰 유니폼에 흰 번호, 남색 테두리라면 테두리가 두 번째 글자 후보가 된다.
        // 두 후보가 모두 기준에 미달할 때만 배경에 맞춰 검정 또는 흰색을 고른다.
        if (number != null && hasReadableContrast(primary, number)) return number;
        if (border != null && hasReadableContrast(primary, border)) return border;
        return bestReadableTextColor(primary);
    }

    // WCAG 큰 텍스트 기준(3:1). 프런트 js/core/utils.js의 TEAM_COLOR_MIN_TEXT_CONTRAST와 동일하게 맞춤 —
    // 등번호처럼 굵고 큰 글자는 일반 텍스트 기준(4.5:1)보다 완화된 3:1이면 충분히 읽힌다.
    private static final double MIN_TEXT_CONTRAST_RATIO = 3.0;

    /**
     * 두 색의 WCAG 명도 대비가 최소 기준(3:1) 이상인지. RGB 유클리드 거리와 달리, 색상(hue)이
     * 다르더라도 둘 다 밝은(또는 둘 다 어두운) 톤이면 낮은 값이 나와 "대비 부족"으로 정확히 잡아낸다
     * — 예: primary #faefc7(옅은 크림색) vs number #c3c4c2(밝은 회색)는 RGB 거리로는 60을 넘지만
     * 실제로는 둘 다 밝은 톤이라 등번호가 잘 안 보이는 케이스.
     */
    private boolean hasReadableContrast(String hex1, String hex2) {
        if (hex1 == null || hex2 == null) return false;
        return contrastRatio(hex1, hex2) >= MIN_TEXT_CONTRAST_RATIO;
    }

    /**
     * 배경색(primary) 대비 가장 읽기 좋은 글자색을 반환.
     * 1) 검정/흰색 중 대비가 더 높은 쪽을 우선 시도 — 기준(3:1) 이상이면 그대로 채택.
     * 2) 검정/흰색 둘 다 기준 미달이면(중간 톤 회색 등 드문 경우) primary의 보색으로 대체.
     * primary가 잘못된 hex 형식이면 판단 불가 — null 반환(호출부의 기존 fallback에 위임).
     */
    private String bestReadableTextColor(String primaryHex) {
        if (parseHex(primaryHex) == null) return null;
        double blackContrast = contrastRatio(primaryHex, "000000");
        double whiteContrast = contrastRatio(primaryHex, "ffffff");
        String best = blackContrast >= whiteContrast ? "000000" : "ffffff";
        if (Math.max(blackContrast, whiteContrast) >= MIN_TEXT_CONTRAST_RATIO) return best;
        return complementColor(primaryHex);
    }

    /** WCAG 상대 휘도 (sRGB 감마 보정 포함). 파싱 실패 시 0(가장 어두운 값)으로 처리. */
    private double relativeLuminance(String hex) {
        int[] c = parseHex(hex);
        if (c == null) return 0;
        // 같은 수치만큼 채널을 올려도 녹색이 파란색보다 밝기에 더 크게 기여한다.
        // 그래서 RGB의 단순 평균 대신 선형으로 바꾼 각 채널에 서로 다른 가중치를 적용한다.
        return 0.2126 * linearizeSrgbChannel(c[0])
             + 0.7152 * linearizeSrgbChannel(c[1])
             + 0.0722 * linearizeSrgbChannel(c[2]);
    }

    /**
     * 상대 휘도 계산에 쓸 선형 채널 값으로 변환한다.
     *
     * @param channel8bit 빨강·초록·파랑 중 한 채널의 0~255 정수값. 0~1로 변환하기 전의 값이다.
     */
    private double linearizeSrgbChannel(int channel8bit) {
        // 저장된 sRGB의 128은 최대 광량의 절반이 아니다. 0~255를 0~1로 정규화한 뒤
        // 어두운 구간은 직선으로, 나머지는 거듭제곱으로 풀어 광량에 비례하는 값으로 바꾼다.
        double v = channel8bit / 255.0;
        return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    /** WCAG 명도 대비 = (밝은 휘도 + 0.05) / (어두운 휘도 + 0.05). 값이 클수록 대비가 좋음(최대 21). */
    private double contrastRatio(String hex1, String hex2) {
        double l1 = relativeLuminance(hex1);
        double l2 = relativeLuminance(hex2);
        // 어느 쪽이 글자이고 어느 쪽이 배경인지에 관계없이 같은 대비가 나와야 한다.
        // 양쪽에 0.05를 더하면 검정도 분모로 쓸 수 있다. 같은 색은 1, 흰색과 검정은 21이다.
        double lighter = Math.max(l1, l2);
        double darker = Math.min(l1, l2);
        return (lighter + 0.05) / (darker + 0.05);
    }

    private String complementColor(String hex) {
        int[] c = parseHex(hex);
        if (c == null) return "ffffff";
        return String.format("%02x%02x%02x", 255 - c[0], 255 - c[1], 255 - c[2]);
    }

    /**
     * 색상 문자열을 빨강·초록·파랑 순서의 정수 배열로 분리한다.
     *
     * @param hex 앞에 #을 붙이거나 생략한 여섯 자리 RGB 문자열. 세 자리 축약형은 지원하지 않는다.
     */
    private int[] parseHex(String hex) {
        if (hex == null) return null;
        // 입력에 붙은 #은 제거하되 각 채널을 정확히 두 자리씩 읽는다.
        // 세 자리 축약형이나 알파 채널을 포함한 값은 이 경로에서 임의로 확장하지 않는다.
        String s = hex.startsWith("#") ? hex.substring(1) : hex;
        if (s.length() != 6) return null;
        try {
            return new int[]{
                Integer.parseInt(s.substring(0, 2), 16),
                Integer.parseInt(s.substring(2, 4), 16),
                Integer.parseInt(s.substring(4, 6), 16)
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ──────────────────────────────────────────────
    // events
    // ──────────────────────────────────────────────

    /**
     * 경기 이벤트(골, 카드, 교체, VAR) 목록을 조립.
     *
     * [이벤트 타입]
     * - "Goal"  : player=득점자, assist=어시스트
     * - "Card"  : player=카드받은 선수, assist=null
     * - "subst" : player=교체아웃 선수, assist=교체인 선수
     * - "Var"   : VAR 판정 (득점 취소 등)
     *
     * @param eventsNode 표시할 경기의 events 배열. 직전 기록을 변환할 때는 해당 팀의 이벤트만 넘긴다.
     * @param homeTeamId 이번 경기의 홈팀 ID. 지난 기록을 변환할 때도 이번 화면에서 어느 쪽에 표시할지 결정한다.
     * @param initialShrinkOverrides 이번에 표시할 양 팀 명단으로 계산한 선수 ID별 축약 이름. 키가 없으면 원래 표시 이름을 유지한다.
     */
    private List<EventDto> buildEvents(JsonNode eventsNode, long homeTeamId, Map<Long, String> initialShrinkOverrides) {
        List<EventDto> result = new ArrayList<>();
        if (!eventsNode.isArray()) return result;

        // 같은 경기 내 동일 선수가 여러 이벤트에 등장해도 로그는 1회만 출력
        Set<Long> loggedPlayerIds = new HashSet<>();

        for (JsonNode e : eventsNode) {
            // 1. 주 관여 선수 이름 → 한글 우선
            long playerId = e.path("player").path("id").asLong();
            String apiPlayerName = e.path("player").path("name").asText();
            String playerNameKo = csvLoader.getPlayerNameKo(playerId);
            String playerNameKoLong = csvLoader.getPlayerNameKoLong(playerId);

            // 이벤트 영역도 라인업/스탯과 동일한 short fallback 규칙을 쓴다.
            ResolvedName resolvedPlayerName = koResolver.resolvePlayerName(playerId, apiPlayerName);
            // 이 경기 안에서 동명이인 충돌이 없으면 이니셜을 1글자로 줄인 표시 이름으로 대체.
            String playerDisplayName = initialShrinkOverrides.getOrDefault(playerId, resolvedPlayerName.displayName());

            // 1-1. 한글 이름 누락 로그 (선수 1인당 1회)
            printMissedPlayerLog(loggedPlayerIds, playerId, playerNameKoLong, apiPlayerName, playerNameKo);

            // 2. assist 선수 처리 (null 가능 — 카드 이벤트 등)
            // 원본 필드 이름은 항상 assist지만 의미는 이벤트 종류에 따라 달라진다.
            // 득점에서는 도움 선수, 교체에서는 교체에 참여한 다른 선수다. 득점만 처리하면
            // 교체 기록의 한쪽 이름에만 이니셜 축약 규칙이 적용될 수 있다.
            JsonNode assistNode = e.path("assist");
            Long assistId = assistNode.path("id").isNull() ? null : assistNode.path("id").asLong();
            ResolvedName resolvedAssistName = null;
            String assistDisplayName = null;
            String assistApiName = null;
            if (assistId != null) {
                assistApiName = assistNode.path("name").asText(null);
                String assistNameKo = csvLoader.getPlayerNameKo(assistId);
                String assistNameKoLong = csvLoader.getPlayerNameKoLong(assistId);

                // assist도 player와 동일한 표시 이름 규칙을 적용한다.
                resolvedAssistName = koResolver.resolvePlayerName(assistId, assistApiName);
                assistDisplayName = initialShrinkOverrides.getOrDefault(assistId, resolvedAssistName.displayName());

                // 2-1. 어시스트 선수 한글 이름 누락 로그 (선수 1인당 1회)
                printMissedPlayerLog(loggedPlayerIds, assistId, assistNameKoLong, assistApiName, assistNameKo);
            }

            // 3. 팀 ID를 홈 팀 ID와 비교해서 side("home"/"away") 결정
            //    comments는 페널티 슛아웃 이벤트에서 "Penalty Shootout"으로 오고, 일반 이벤트는 null
            JsonNode commentsNode = e.path("comments");
            result.add(EventDto.builder()
                    .elapsed(e.path("time").path("elapsed").asInt())
                    .extra(e.path("time").path("extra").isNull() ? null : e.path("time").path("extra").asInt())
                    .side(e.path("team").path("id").asLong() == homeTeamId ? "home" : "away")
                    .teamId(e.path("team").path("id").asLong())
                    .playerId(playerId)
                    .playerName(playerDisplayName)
                    .playerNameKoLong(resolvedPlayerName.longName())
                    .playerOrigName(apiPlayerName)
                    .assistId(assistId)
                    .assistName(assistDisplayName)
                    .assistNameKoLong(resolvedAssistName == null ? null : resolvedAssistName.longName())
                    .assistOrigName(assistApiName)
                    .type(e.path("type").asText())
                    .detail(e.path("detail").asText())
                    .comments(commentsNode.isNull() ? null : commentsNode.asText())
                    .build());
        }
        return result;
    }

    /**
     * 한글 이름이 없는 선수의 등록 정보를 로그에 남긴다.
     *
     * @param playerIds 이번 처리에서 이미 확인한 ID 집합. 새 ID를 직접 추가해 같은 선수를 한 번만 기록한다.
     * @param playerId 선수 고유 ID. 등번호와 구분한다.
     * @param playerNameKoLong CSV에서 찾은 한글 전체 이름. 없으면 null이다.
     * @param playerApiName 누락된 선수를 CSV에 등록할 때 확인할 API 원문
     * @param playerNameKo CSV에서 찾은 한글 약칭. 전체 이름과 약칭이 모두 없을 때만 누락으로 기록한다.
     */
    private void printMissedPlayerLog(Set<Long> playerIds, Long playerId, String playerNameKoLong, String playerApiName, String playerNameKo) {
        // 한 선수가 득점과 교체에 모두 등장해도 같은 누락 로그를 반복하지 않는다.
        // Set.add의 반환값은 이번 집합에 처음 추가됐을 때만 참이다. 이벤트 자체는 모두 유지한다.
        if (playerIds.add(playerId)) {
            if (playerNameKo == null && playerNameKoLong == null) {
                log.info("[KO_NAME_NEEDED] id={}, name={}", playerId, playerApiName);
            } else if (playerNameKo == null) {
                log.info("[KO_NAME_SHORT_NEEDED] id={}, name={}", playerId, playerApiName);
            } else if (playerNameKoLong == null) {
                log.info("[KO_NAME_LONG_NEEDED] id={}, name={}", playerId, playerApiName);
            }
        }
    }

    // ──────────────────────────────────────────────
    // teamStats
    // ──────────────────────────────────────────────

    /**
     * 홈/원정 팀 스탯을 List로 조립. 결과 리스트는 항상 2개 (홈, 원정 순).
     *
     * [API 응답 구조]
     * statistics: [ { team: {...}, statistics: [ {type: "Shots on Goal", value: 3}, ... ] }, ... ]
     * type-value 배열을 Map으로 변환 후 각 필드에 매핑.
     *
     * [value 타입 주의]
     * 대부분은 Integer이지만 "Ball Possession", "Passes %" 는 "31%" 같은 String으로 옴.
     * 해당 필드는 String 타입으로 선언되어 있음.
     *
     * @param statsNode 현재 경기의 팀별 statistics 배열. 선수 개인 통계와 구조가 다르다.
     * @param homeTeamId 팀별 통계를 홈과 원정으로 구분할 현재 경기의 홈팀 ID
     */
    private List<TeamStatsDto> buildTeamStats(JsonNode statsNode, long homeTeamId) {
        List<TeamStatsDto> result = new ArrayList<>();
        if (!statsNode.isArray()) return result;

        for (JsonNode entry : statsNode) {
            // 1. 팀 ID로 side 결정
            long teamId = entry.path("team").path("id").asLong();

            // 2. [ {type, value}, ... ] 배열을 type → value Map으로 변환
            Map<String, JsonNode> m = toStatMap(entry.path("statistics"));

            // 3. Map에서 각 스탯 값 꺼내 DTO 필드에 매핑
            result.add(TeamStatsDto.builder()
                    .teamId(teamId)
                    .side(teamId == homeTeamId ? "home" : "away")
                    .shotsOnGoal(intStat(m, "Shots on Goal"))
                    .shotsOffGoal(intStat(m, "Shots off Goal"))
                    .totalShots(intStat(m, "Total Shots"))
                    .blockedShots(intStat(m, "Blocked Shots"))
                    .shotsInsidebox(intStat(m, "Shots insidebox"))
                    .shotsOutsidebox(intStat(m, "Shots outsidebox"))
                    .fouls(intStat(m, "Fouls"))
                    .freeKicks(intStat(m,"Free Kicks"))
                    .cornerKicks(intStat(m, "Corner Kicks"))
                    .offsides(intStat(m, "Offsides"))
                    .ballPossession(strStat(m, "Ball Possession"))  // "31%" 형식
                    .yellowCards(intStat(m, "Yellow Cards"))
                    .redCards(intStat(m, "Red Cards"))
                    .goalkeeperSaves(intStat(m, "Goalkeeper Saves"))
                    .totalPasses(intStat(m, "Total passes"))
                    .passesAccurate(intStat(m, "Passes accurate"))
                    .passesPercent(strStat(m, "Passes %"))          // "60%" 형식
                    .expectedGoals(strStat(m,"expected_goals"))
                    .goalsPrevented(strStat(m, "goals_prevented"))
                    .build());
        }
        return result;
    }

    // ──────────────────────────────────────────────
    // lineups
    // ──────────────────────────────────────────────

    // 선발과 벤치의 출처를 한 번 결정하고 이름 중복 판정과 응답 생성에 함께 사용한다.
    record LineupSelection(JsonNode current, PreviousLineupLookup.Source previous) {
        // current는 이번 경기에서 받은 팀 항목이고 previous는 직전 경기에서 보충한 자료다.
        //   current에 선발 있음     → 선발과 벤치 모두 현재 자료를 사용한다.
        //   current에 벤치만 있음   → 지난 선발을 쓰되 현재 벤치를 유지한다.
        //   current 자체가 없음     → 직전 자료가 있을 때만 선발과 벤치를 함께 가져온다.
        //   양쪽 모두 없음          → lineup()이 null이므로 호출자는 bench()를 호출하지 않는다.
        // 이 구분은 지난 경기를 찾았을 때의 선택 규칙이다. 못 찾으면 현재 자료만 남긴다.
        JsonNode lineup() {
            return previous == null ? current : previous.lineup();
        }

        // 선발보다 교체 명단이 먼저 도착할 수 있다. 이때 현재 벤치는 유지하고 선발만 보충한다.
        boolean previousBench() {
            return previous != null && (current == null || current.path("substitutes").isEmpty());
        }

        JsonNode bench() {
            return (previousBench() ? previous.lineup() : current).path("substitutes");
        }
    }

    /**
     * 응답 배열의 순서를 가정하지 않고 팀 ID로 현재 명단을 찾는다.
     * 한 명이라도 선발에 등록돼 있으면 공식 명단을 우선한다. 양 팀을 따로 판정하므로
     * 먼저 발표된 팀의 명단과 상대 팀의 지난 경기 명단을 동시에 표시할 수 있다.
     *
     * @param data 현재 경기의 상세 응답 한 건. 두 팀의 lineups와 킥오프 정보가 들어 있다.
     * @param fixtureId 이번에 화면에서 열어 본 경기의 ID
     * @param teamId 선발을 확인할 한 팀의 ID. 배열 순서 대신 이 값으로 해당 팀을 찾는다.
     * @param refresh 현재 선발이 없을 때 {@code true}면 직전 명단을 다시 찾고 {@code false}면 기존 조회 결과를 재사용한다.
     */
    LineupSelection selectLineup(JsonNode data, long fixtureId, long teamId, boolean refresh) {
        JsonNode current = null;
        for (JsonNode lineup : data.path("lineups")) {
            if (lineup.path("team").path("id").asLong() != teamId) continue;
            current = lineup;
            break;
        }
        if (current != null && !current.path("startXI").isEmpty()) return new LineupSelection(current, null);
        try {
            // 여기까지 왔다는 것은 이번 경기의 공식 선발이 아직 비었다는 뜻이다.
            // 직전 명단이 늦게 등록된 경우에도 사용자가 누른 새로고침 한 번으로 확인할 수 있게
            // 현재 경기 상세를 읽을 때 받은 refresh를 팀별 보충 조회까지 그대로 전달한다.
            return new LineupSelection(current, previousLineups.find(fixtureId, teamId, data.path("fixture"), refresh).orElse(null));
        } catch (RuntimeException ex) {
            log.warn("Previous lineup unavailable fixtureId={} teamId={}", fixtureId, teamId, ex);
            return new LineupSelection(current, null);
        }
    }

    // 실제 노출할 선수만 모은 뒤 한 번 판정한 이름을 선발·벤치·이벤트에 공통으로 사용한다.
    /**
     * 선발과 벤치에 보이는 선수만 모아 이 경기에서 줄여 쓸 이니셜을 결정한다.
     *
     * @param home 홈에 실제로 표시할 선발과 벤치의 출처를 담은 선택 결과
     * @param away 원정의 선택 결과. 홈 선수와 이름이 겹치는지도 함께 검사한다.
     */
    Map<Long, String> lineupInitials(LineupSelection home, LineupSelection away) {
        // 지난 경기 선발이 이번 경기 벤치에도 있으면 같은 선수를 두 명으로 세지 않는다.
        Set<Long> ids = new HashSet<>();
        for (var team : List.of(home, away)) {
            if (team.lineup() == null) continue;
            // bench()는 현재 벤치가 있으면 그것을 우선한다. lineup()의 substitutes를 직접 읽으면
            // 선발만 과거 자료인 경우에 지난 벤치를 잘못 검사한다. 같은 ID의 중복 등장은 한 번만 센다.
            for (var rows : List.of(team.lineup().path("startXI"), team.bench())) {
                for (JsonNode row : rows) ids.add(row.path("player").path("id").asLong());
            }
        }
        return koResolver.computeInitialShrinkOverrides(ids);
    }

    /**
     * 선택한 명단을 화면에서 사용하는 형식으로 변환한다. 감독은 현재 경기 정보를 먼저 쓴다.
     * 직전 경기 기록의 홈·원정 표기도 이번 경기의 홈 팀 ID를 기준으로 다시 계산한다.
     *
     * @param team 한 팀의 현재 자료와 필요할 때 보충한 직전 자료. 선발과 벤치의 출처가 다를 수 있다.
     * @param homeTeamId 이번 경기의 홈팀 ID. 지난 기록을 변환할 때도 이번 화면에서 어느 쪽에 표시할지 결정한다.
     * @param names 이번에 표시할 양 팀 명단으로 계산한 선수 ID별 축약 이름. 키가 없으면 원래 표시 이름을 유지한다.
     */
    LineupDto resolveLineup(LineupSelection team, long homeTeamId, Map<Long, String> names) {
        JsonNode lineup = team.lineup();
        if (lineup == null) return null;
        var source = team.previous();
        try {
            CoachDto coach = team.current() == null ? null : buildCoach(team.current().path("coach"));
            if (coach == null && source != null) coach = buildCoach(lineup.path("coach"));
            var previous = source == null ? null : new PreviousFixtureDto(source.fixtureId(), team.previousBench(),
                    buildEvents(source.events(), homeTeamId, names),
                    buildPlayerStats(source.players(), homeTeamId, names).stream()
                            .map(PreviousFixtureDto.PlayerStat::from).toList());
            return LineupDto.builder()
                    .formation(lineup.path("formation").asText(null))
                    .startXi(buildPlayerList(lineup.path("startXI"), names))
                    .substitutes(buildSubstitutePlayerList(team.bench(), names))
                    .coach(coach)
                    .previousFixture(previous)
                    .build();
        } catch (RuntimeException ex) {
            // 이 재호출은 최대 한 번이다. 지난 기록을 변환하지 못하면 current만 넣어 다시 만들고
            // 그때도 실패하면 source가 없으므로 예외를 전달한다. selectLineup으로 돌아가지 않아서
            // 실패한 과거 경기를 다시 요청하거나 무한히 같은 명단을 조립하지 않는다.
            if (source == null) throw ex;
            log.warn("Previous lineup conversion failed fixtureId={}", source.fixtureId(), ex);
            // 변환에 실패하면 과거 자료를 제거한 상태로 한 번만 재시도한다. 현재 자료의 오류는 전파한다.
            return resolveLineup(new LineupSelection(team.current(), null), homeTeamId, names);
        }
    }

    // 현재 경기와 지난 경기 모두 같은 한글 이름 및 긴 이름 규칙을 적용한다.
    /**
     * 감독 정보가 유효한지 확인한 뒤 표시 이름을 결정한다.
     *
     * @param coachNode 한 팀의 coach 객체. 이름과 ID가 모두 비어 있으면 감독 정보가 없는 것으로 처리한다.
     */
    private CoachDto buildCoach(JsonNode coachNode) {
        long coachId = coachNode.path("id").asLong();
        String coachApiName = coachNode.path("name").asText("");
        // 제공자가 빈 감독을 대시 하나로 보내기도 한다. 이런 항목을 실제 감독으로 만들면
        // resolveLineup에서 현재 감독이 있다고 판단해 직전 감독을 확인할 기회가 사라진다.
        // 이름만 있는 감독은 ID가 없어도 이름으로 찾을 수 있어 남겨 둔다.
        if (coachId == 0 && (coachApiName.isBlank() || "-".equals(coachApiName))) return null;
        String coachKo = csvLoader.getCoachNameKo(coachId);
        String coachKoLong = csvLoader.getCoachNameKoLong(coachId);

        // 감독도 선수와 동일하게 "표시 이름 + long fallback"을 한 번에 계산한다.
        ResolvedName resolvedCoachName = koResolver.resolveCoachName(coachId, coachApiName);

        if (coachKo == null && coachKoLong == null) {
            log.info("[KO_COACH_NAME_NEEDED] id={}, name={}", coachId, coachApiName);
        } else if (coachKo == null) {
            log.info("[KO_COACH_NAME_SHORT_NEEDED] id={}, name={}", coachId, coachApiName);
        } else if (coachKoLong == null) {
            log.info("[KO_COACH_NAME_LONG_NEEDED] id={}, name={}", coachId, coachApiName);
        }

        return CoachDto.builder()
                .coachId(coachId)
                .name(resolvedCoachName.displayName())
                .nameKoLong(resolvedCoachName.longName())
                .build();
    }

    /**
     * startXI 또는 substitutes 배열을 PlayerDto 리스트로 변환.
     * 각 item은 { player: { id, name, number, pos, grid } } 구조.
     * grid는 선발만 있고 벤치는 null임 (ex. "2:3" = 2행 3열 포지션).
     *
     * @param listNode 선발과 별도로 선택한 substitutes 배열. 이번 경기의 벤치가 먼저 도착했으면 그것을 사용한다.
     * @param initialShrinkOverrides 이번에 표시할 양 팀 명단으로 계산한 선수 ID별 축약 이름. 키가 없으면 원래 표시 이름을 유지한다.
     */
    private List<PlayerDto> buildSubstitutePlayerList(JsonNode listNode, Map<Long, String> initialShrinkOverrides) {
        List<PlayerDto> result = buildPlayerList(listNode, initialShrinkOverrides);
        // 벤치는 선발과 달리 포메이션 좌표가 없다. 포지션을 먼저 묶고 같은 묶음 안에서만
        // 번호로 정렬한다. 선발에도 이 정렬을 적용하면 원본의 포메이션 배치 순서가 달라진다.
        result.sort(Comparator
                .comparingInt((PlayerDto player) -> positionOrder(player.getPos()))
                .thenComparingInt(PlayerDto::getNumber));
        return result;
    }

    private int positionOrder(String pos) {
        if (pos == null) return UNKNOWN_POSITION_ORDER;

        return switch (pos) {
            case "G" -> 0;
            case "D" -> 1;
            case "M" -> 2;
            case "F" -> 3;
            default -> UNKNOWN_POSITION_ORDER;
        };
    }

    /**
     * 포메이션과 명단에 표시할 선수 정보를 만든다.
     *
     * @param listNode 선발 또는 벤치의 선수 배열. 원본 순서를 유지하며 각 항목의 player 객체를 읽는다.
     * @param initialShrinkOverrides 이번에 표시할 양 팀 명단으로 계산한 선수 ID별 축약 이름. 키가 없으면 원래 표시 이름을 유지한다.
     */
    private List<PlayerDto> buildPlayerList(JsonNode listNode, Map<Long, String> initialShrinkOverrides) {
        List<PlayerDto> result = new ArrayList<>();
        if (!listNode.isArray()) return result;

        for (JsonNode item : listNode) {
            JsonNode p = item.path("player");

            // 1. 선수 ID로 한글 이름 조회, 없으면 영문 + 로그
            long playerId = p.path("id").asLong();
            String apiName = p.path("name").asText();
            String nameKo = csvLoader.getPlayerNameKo(playerId);
            String nameKoLong = csvLoader.getPlayerNameKoLong(playerId);

            // 라인업 name 필드도 다른 섹션과 같은 fallback 규칙을 써야 표기가 일관된다.
            ResolvedName resolvedPlayerName = koResolver.resolvePlayerName(playerId, apiName);
            // 이 경기 안에서 동명이인 충돌이 없으면 이니셜을 1글자로 줄인 표시 이름으로 대체.
            String displayName = initialShrinkOverrides.getOrDefault(playerId, resolvedPlayerName.displayName());

            if (nameKo == null && nameKoLong == null) {
                log.info("[KO_NAME_NEEDED] id={}, name={}, pos={}", playerId, apiName, p.path("pos").asText());
            } else if (nameKo == null) {
                log.info("[KO_NAME_SHORT_NEEDED] id={}, name={}, pos={}", playerId, apiName, p.path("pos").asText());
            } else if (nameKoLong == null) {
                log.info("[KO_NAME_LONG_NEEDED] id={}, name={}, pos={}", playerId, apiName, p.path("pos").asText());
            }

            // 2. 선수 사진 URL — API가 제공하는 lineup 응답엔 photo 필드가 없으므로 ID로 직접 구성
            String photoUrl = koResolver.buildPlayerPhotoUrl(playerId);

            // 3. grid는 벤치 선수면 null → isNull() 체크 후 처리
            JsonNode gridNode = p.path("grid");
            result.add(PlayerDto.builder()
                    .playerId(playerId)
                    .name(displayName)
                    .nameKoLong(resolvedPlayerName.longName())
                    .origName(apiName)
                    .photoUrl(photoUrl)
                    .number(p.path("number").asInt())
                    .pos(p.path("pos").asText(null))        // "G" | "D" | "M" | "F"
                    .grid(gridNode.isNull() ? null : gridNode.asText(null))
                    .build());
        }
        return result;
    }

    // ──────────────────────────────────────────────
    // playerStats
    // ──────────────────────────────────────────────

    /**
     * 선수 개인 스탯을 조립. 프론트에서 선수 클릭 시 팝업에 사용될 데이터.
     *
     * [API 응답 구조]
     * players: [
     *   { team: {...}, players: [ { player: {id,name,photo}, statistics: [{games,shots,...}] }, ... ] },
     *   { team: {...}, players: [ ... ] }
     * ]
     * 홈팀 entry와 원정팀 entry 두 개가 배열로 오고, 각 팀의 선수 배열이 안에 있음.
     *
     * @param playersNode 팀별 players 배열. 각 팀 안에 다시 선수 목록과 개인 통계가 있다.
     * @param homeTeamId 이번 경기의 홈팀 ID. 지난 기록을 변환할 때도 이번 화면에서 어느 쪽에 표시할지 결정한다.
     * @param initialShrinkOverrides 이번에 표시할 양 팀 명단으로 계산한 선수 ID별 축약 이름. 키가 없으면 원래 표시 이름을 유지한다.
     */
    private List<PlayerStatsDto> buildPlayerStats(JsonNode playersNode, long homeTeamId, Map<Long, String> initialShrinkOverrides) {
        List<PlayerStatsDto> result = new ArrayList<>();
        if (!playersNode.isArray()) return result;

        // 1. 홈팀/원정팀 entry 순회
        // 원본은 팀 → 선수 → 통계 묶음의 세 단계지만 응답은 선수별 목록 하나다.
        // 팀을 순회할 때 홈 여부를 정한 다음 자식 선수에 전달한다. 여기서 통계가 없는 선수를
        // 건너뛰어도 선발 명단은 별도의 startXI에서 만들기 때문에 선수가 명단에서 사라지지 않는다.
        for (JsonNode teamEntry : playersNode) {
            long teamId = teamEntry.path("team").path("id").asLong();
            String side = teamId == homeTeamId ? "home" : "away";

            // 2. 해당 팀 선수 목록 순회
            for (JsonNode item : teamEntry.path("players")) {
                JsonNode p = item.path("player");
                long playerId = p.path("id").asLong();
                String apiName = p.path("name").asText();

                // 개인 스탯 영역도 같은 이름 규칙을 써야 화면 간 표기 차이가 없어진다.
                ResolvedName resolvedPlayerName = koResolver.resolvePlayerName(playerId, apiName);
                // 이 경기 안에서 동명이인 충돌이 없으면 이니셜을 1글자로 줄인 표시 이름으로 대체.
                String playerDisplayName = initialShrinkOverrides.getOrDefault(playerId, resolvedPlayerName.displayName());

                // 3. statistics는 배열이지만 항상 1개만 들어있음 → get(0) 사용
                JsonNode stats = item.path("statistics").get(0);
                if (stats == null) continue;

                // 4. 스탯 섹션별로 노드 미리 꺼내기 (가독성 + 중복 path 호출 방지)
                JsonNode games = stats.path("games");
                JsonNode shots = stats.path("shots");
                JsonNode goals = stats.path("goals");
                JsonNode passes = stats.path("passes");
                JsonNode tackles = stats.path("tackles");
                JsonNode duels = stats.path("duels");
                JsonNode dribbles = stats.path("dribbles");
                JsonNode fouls = stats.path("fouls");
                JsonNode cards = stats.path("cards");

                // API-Football의 players stats "passes.accuracy"는 실제로는 패스 성공률(%)이 아니라
                // 패스 성공 횟수(개수)를 담고 있음 — passesSuccessful로 원본을 보존하고,
                // 진짜 성공률은 passesSuccessful/passesTotal로 별도 계산한다.
                Integer passesSuccessful = nullableInt(passes.path("accuracy"));
                Integer passesTotalCount = nullableInt(passes.path("total"));

                // 5. DTO 조립 — 대부분의 스탯은 null 가능이므로 nullableInt() 사용
                result.add(PlayerStatsDto.builder()
                        .playerId(playerId)
                        .playerName(playerDisplayName)
                        .playerNameKoLong(resolvedPlayerName.longName())
                        .playerPhotoUrl(koResolver.toMediaCdnUrl(p.path("photo").asText()))
                        .side(side)
                        .minutes(nullableInt(games.path("minutes")))
                        .number(games.path("number").asInt())
                        .position(games.path("position").asText())
                        .rating(games.path("rating").isNull() ? null : games.path("rating").asText()) // "7.5" 형식
                        .captain(games.path("captain").asBoolean(false))
                        .substitute(games.path("substitute").asBoolean(false))
                        .shotsTotal(nullableInt(shots.path("total")))
                        .shotsOn(nullableInt(shots.path("on")))
                        .goalsScored(nullableInt(goals.path("total")))
                        .goalsConceded(nullableInt(goals.path("conceded")))
                        .assists(nullableInt(goals.path("assists")))
                        .saves(nullableInt(goals.path("saves")))    // GK 전용
                        .passesTotal(passesTotalCount)
                        .passesKey(nullableInt(passes.path("key")))
                        .passesSuccessful(passesSuccessful)
                        .passesAccuracy(calcPassAccuracyPercent(passesSuccessful, passesTotalCount))
                        .tacklesTotal(nullableInt(tackles.path("total")))
                        .tacklesBlocks(nullableInt(tackles.path("blocks")))
                        .tacklesInterceptions(nullableInt(tackles.path("interceptions")))
                        .duelsTotal(nullableInt(duels.path("total")))
                        .duelsWon(nullableInt(duels.path("won")))
                        .dribblesAttempts(nullableInt(dribbles.path("attempts")))
                        .dribblesSuccess(nullableInt(dribbles.path("success")))
                        .foulsDrawn(nullableInt(fouls.path("drawn")))
                        .foulsCommitted(nullableInt(fouls.path("committed")))
                        .yellowCards(cards.path("yellow").asInt(0))
                        .redCards(cards.path("red").asInt(0))
                        .build());
            }
        }
        return result;
    }

    /**
     * API Football의 short status 값을 프론트가 사용하는 내부 코드로 변환.
     *
     * ET(연장전)는 경과 시간으로 ET1(전반)/ET2(후반) 구분:
     *   elapsed <= 105 → ET1 (연장 전반, 90~105분)
     *   elapsed >  105 → ET2 (연장 후반, 105~120분)
     *
     * 승부차기 진행 중("P")은 PSO, 승부차기 포함 종료("PEN")는 FT.
     * 종료 상태를 FT로 통합해도 승부차기 점수는 별도 필드에 남으므로 결과 화면에서 구분할 수 있다.
     *
     * @param shortStatus API의 경기 상태 코드. 예를 들어 P는 승부차기 진행 중이고 PEN은 승부차기 종료다.
     * @param elapsed 킥오프부터 센 경과 분. ET일 때 105분까지 연장 전반, 그 이후는 연장 후반으로 구분한다.
     */
    private String mapStatus(String shortStatus, int elapsed) {
        return switch (shortStatus) {
            case "1H"               -> "1H";
            case "HT"               -> "HT";
            case "2H"               -> "2H";
            case "ET"               -> elapsed <= 105 ? "ET1" : "ET2";
            case "P"                -> "PSO"; // 승부차기 진행 중
            case "FT", "AET", "PEN" -> "FT";  // 정규/연장/승부차기 종료 모두 FT
            case "NS"               -> "NS";
            default                 -> shortStatus; // BT(휴식), SUSP 등 예외 상황 그대로 전달
        };
    }

    /**
     * statistics 배열 [ {type: "...", value: ...}, ... ] 을
     * type → value JsonNode Map으로 변환.
     * buildTeamStats에서 intStat/strStat 조회 시 사용.
     */
    private Map<String, JsonNode> toStatMap(JsonNode statsArray) {
        Map<String, JsonNode> map = new HashMap<>();
        if (statsArray.isArray()) {
            for (JsonNode s : statsArray) {
                // 팀마다 지표의 개수와 순서가 다를 수 있다. 예를 들어 한 팀에만 유효 슈팅 값이 없을 때
                // 배열 위치로 읽으면 뒤의 모든 지표가 한 칸씩 밀린다. type으로 찾으면 해당 값만 비게 된다.
                map.put(s.path("type").asText(), s.path("value"));
            }
        }
        return map;
    }

    /**
     * 스탯 Map에서 Integer 값을 꺼냄.
     * value가 null이거나 key가 없으면 null 반환 (API에서 null로 오는 경우 많음).
     */
    private Integer intStat(Map<String, JsonNode> m, String key) {
        JsonNode n = m.get(key);
        return (n == null || n.isNull()) ? null : n.asInt();
    }

    /**
     * 스탯 Map에서 String 값을 꺼냄.
     * "Ball Possession"(ex. "31%"), "Passes %"(ex. "60%") 등 퍼센트 형식에 사용.
     */
    private String strStat(Map<String, JsonNode> m, String key) {
        JsonNode n = m.get(key);
        return (n == null || n.isNull()) ? null : n.asText();
    }

    /**
     * JsonNode에서 Integer를 꺼내되, null/missing이면 null 반환.
     * API Football 선수 스탯은 뛰지 않은 항목은 null로 오기 때문에 일괄 처리용으로 사용.
     */
    private Integer nullableInt(JsonNode node) {
        return (node == null || node.isNull() || node.isMissingNode()) ? null : node.asInt();
    }

    /**
     * 패스 성공률(%)을 성공 횟수/전체 횟수로 직접 계산. 둘 중 하나라도 없거나 전체가 0이면 null.
     * % 기호는 붙이지 않음 (프런트에서 표시 시 붙임).
     *
     * @param successful 성공한 패스 횟수. 이미 계산한 퍼센트 값이 아니다.
     * @param total 전체 패스 시도 횟수. 0이거나 두 횟수 중 하나라도 없으면 비율을 계산하지 않는다.
     */
    private String calcPassAccuracyPercent(Integer successful, Integer total) {
        if (successful == null || total == null || total == 0) return null;
        // 성공 횟수와 시도 횟수의 비율을 마지막에 한 번만 반올림한다.
        // 예를 들어 3회 중 2회 성공이면 67이다. 정수 나눗셈을 먼저 하면 0으로 잘린다.
        return String.valueOf(Math.round(successful * 100.0 / total));
    }

    private record TeamColors(String primary, String number) {}
    private record InjuryPlayerExtra(String playerNameKoLong, Integer number) {}
}
