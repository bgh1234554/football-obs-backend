package com.github.baek.footballobsbackend.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.baek.footballobsbackend.client.ApiFootballClient;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.PlayerBirthDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatCardsDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatDribblesDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatDuelsDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatFoulsDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatGamesDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatGoalsDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatLeagueDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatPassesDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatPenaltyDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatShotsDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatSubstitutesDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatTacklesDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.StatTeamDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.PlayerInfoDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.PlayerSeasonStatDto;
import com.github.baek.footballobsbackend.dto.stats.PlayerProfileStatResponseDto;
import com.github.baek.footballobsbackend.dto.search.PlayerSearchItemDto;
import com.github.baek.footballobsbackend.dto.search.PlayerSearchResponseDto;
import com.github.baek.footballobsbackend.error.ApiException;
import com.github.baek.footballobsbackend.error.ErrorCode;
import com.github.baek.footballobsbackend.util.CsvLoader;
import com.github.baek.footballobsbackend.util.KoResolver;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 선수 스탯 조회 서비스.
 *
 * [시즌 결정 규칙]
 * 추춘제(유럽 빅리그 등, 8월 개막)와 춘추제(K리그 등, 3월 개막) 리그가 섞여 있어
 * fixture 하나만 보고 어느 쪽인지 판별하기 어렵다 - 그래서 리그 종류를 따지지 않고
 * "지난 시즌은 최소 하나는 항상 보이게" 하는 걸 우선해 연도 3개(6월까지)/2개(7월부터)로 단순화한다.
 * 6월 30일까지: 올해 + 작년 + 재작년 3시즌 호출 (예: 2027년 3월이면 2027+2026+2025)
 * 7월 1일부터: 올해 + 작년 2시즌 호출 (예: 2027년 9월이면 2027+2026)
 * 데이터 없는 시즌은 API 응답이 비어서(response.isEmpty()) 결과 Map에서 자동으로 빠진다.
 * 결과 Map의 key는 시즌 연도 문자열 ("2025", "2026"), 오래된 시즌부터 순서대로 삽입.
 *
 * [한글화 우선순위]
 * 선수 단축명 : name_ko_short → name_short(CSV) → API name
 * 선수 풀네임  : name_ko_long  → name_long(CSV)  → API firstname + lastname
 * 국적        : players.csv nationality → teams.csv 한글명 → CSV 영문 → API 값
 * 팀명        : ko_name(id 조회) → team_name(CSV English) → API name
 * 리그명      : league_name_ko  → league_name(CSV English) → API name
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlayerService {

    private final ApiFootballClient apiClient;
    private final CsvLoader csvLoader;
    private final KoResolver koResolver;

    // ──────────────────────────────────────────────
    // Public API
    // ──────────────────────────────────────────────

    /**
     * 숫자는 ID, 문자는 공백을 보존한 영문 이름으로 원본 한 페이지를 검색한다.
     *
     * @param input 선수 ID 또는 검색할 이름. 숫자만 입력하면 ID로 해석하며 이름은 최소 4자여야 한다.
     * @param requestedPage 1부터 시작하는 페이지 번호. ID 검색은 유효한 번호를 받아도 첫 페이지만 조회한다.
     */
    public PlayerSearchResponseDto searchPlayers(String input, String requestedPage) {
        // 숫자만 들어오면 선수 ID로, 그 밖의 입력은 이름으로 검색한다.
        // ID는 00042와 42가 같은 조회이므로 숫자로 읽었다가 문자열로 되돌려 주소를 통일한다.
        // 이름 검색의 최소 길이는 화면에 보이는 문자와 UTF-16 길이가 달라질 수 있어
        // 코드 포인트 수로 확인한다. 보조 평면 문자 하나가 길이 두 칸을 차지하는 경우가 그 예다.
        String query = input == null ? "" : input;
        if (query.strip().matches("[0-9]+")) query = query.strip();
        int page;
        try {
            page = Integer.parseInt(requestedPage);
            if (page < 1 || query.isBlank() || query.length() > 128) throw new NumberFormatException();
            if (query.matches("[0-9]+")) {
                if (Long.parseLong(query) <= 0) throw new NumberFormatException();
            } else if (query.codePointCount(0, query.length()) < 4) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.INVALID_PLAYER_SEARCH);
        }
        // ID는 단건이므로 원본 1페이지만 조회한다.
        boolean byId = query.matches("[0-9]+");
        if (byId) query = String.valueOf(Long.parseLong(query));
        // ID 검색의 결과는 한 선수에 한정하므로 이름 검색에서 몇 페이지를 보다가 넘어왔든
        // 첫 페이지를 요청한다. 페이지 번호도 응답을 만들 때 같은 기준으로 1로 고정한다.
        JsonNode root = apiClient.searchPlayerProfiles(query, byId ? 1 : page);
        List<PlayerSearchItemDto> players = new ArrayList<>();
        for (JsonNode item : root.path("response")) {
            JsonNode node = item.path("player");
            long id = node.path("id").asLong();
            if (id <= 0) continue;
            PlayerInfoDto info = buildPlayerInfo(node, id);
            String englishName = (node.path("firstname").asText("") + " " + node.path("lastname").asText("")).strip();
            if (englishName.isEmpty()) englishName = node.path("name").asText("");
            String fullName = info.getFullName();
            if (fullName == null || fullName.isBlank()) fullName = info.getName();
            players.add(new PlayerSearchItemDto(id, info.getName(), fullName, englishName,
                    info.getPhotoUrl(), info.getNationality(), node.path("age").isNumber() ? node.path("age").asInt() : null,
                    node.path("number").isNumber() ? node.path("number").asInt() : null, nullableStr(node.path("position"))));
        }
        return new PlayerSearchResponseDto(players, byId ? 1 : root.path("paging").path("current").asInt(),
                byId ? 1 : Math.max(1, root.path("paging").path("total").asInt()));
    }

    /**
     * 선수 ID로 선수 기본 정보 + 시즌별 대회 스탯을 반환.
     * statistics key: 시즌 연도 문자열, value: 해당 시즌의 대회별 스탯 리스트
     *
     * @param playerId API Football 선수 ID
     * @return 선수 프로필 + 시즌별 스탯. 데이터 없으면 PLAYER_NOT_FOUND 예외.
     */
    public PlayerProfileStatResponseDto getPlayerStats(long playerId) {
        // DEBUG 시작/종료 로그. 자세한 설계는 docs/logging.md.
        log.debug("getPlayerStats start playerId={}", playerId);
        long startedAt = System.nanoTime();

        if (playerId == 0) throw new ApiException(ErrorCode.PLAYER_NOT_FOUND);

        // 1. 6월 30일 기준으로 호출할 시즌 개수 결정. 리그가 추춘제인지 춘추제인지 안 가리고
        //    올해(year)와 작년(year-1)은 항상 포함하고, 상반기(1~6월)에는 추춘제의
        //    지난 시즌도 볼 수 있도록 재작년(year-2)을 추가로 호출한다.
        LocalDate today = LocalDate.now();
        int year = today.getYear();
        boolean includeTwoYearsAgo = today.isBefore(LocalDate.of(year, 7, 1));
        // 예를 들어 2026년 5월에는 2025년에 시작한 리그가 아직 진행 중일 수 있다.
        // 직전 완료 시즌을 보려면 2024년도 필요하다. 7월 1일부터는 2025·2026년만 조회한다.
        List<Integer> seasons = includeTwoYearsAgo
                ? List.of(year - 2, year - 1, year)
                : List.of(year - 1, year);

        // 2. 시즌별로 API 호출 → DTO 조립
        // 삽입 순서 보장을 위해 LinkedHashMap으로 구현
        PlayerInfoDto player = null;
        Map<String, List<PlayerSeasonStatDto>> result = new LinkedHashMap<>();
        for (int season : seasons) {
            JsonNode response = apiClient.getPlayerStats(playerId, season);
            if (response == null || !response.isArray() || response.isEmpty()) continue;
            JsonNode item = response.get(0);
            if (player == null) {
                player = buildPlayerInfo(item.path("player"), playerId);
            }
            result.put(String.valueOf(season), buildSeasonStats(item.path("statistics")));
        }

        // 시즌 스탯이 없을 때: /players/profiles 로 선수 프로필만이라도 반환
        // (이름·사진이 있어야 ID 연결 팝업이 정상 동작함)
        // 시즌 통계가 한 건도 없는 경우에도 선수 프로필은 존재할 수 있다.
        // 선수 자체를 찾지 못한 경우와 통계 탭에 표시할 기록만 없는 경우를 구분한다.
        if (result.isEmpty()) {
            JsonNode profileResponse = apiClient.getPlayerProfile(playerId);
            if (profileResponse != null && profileResponse.isArray() && !profileResponse.isEmpty()) {
                player = buildPlayerInfo(profileResponse.get(0).path("player"), playerId);
                log.debug("getPlayerStats done playerId={} seasons=0 profileFallback=true durationMs={}",
                        playerId, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
                return PlayerProfileStatResponseDto.builder()
                        .player(player)
                        .statistics(result)   // 빈 map — 프론트에서 "스탯 없음" 처리
                        .build();
            }
            log.debug("getPlayerStats done playerId={} found=false durationMs={}",
                    playerId, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            throw new ApiException(ErrorCode.STAT_NOT_AVAILABLE);
        }

        log.debug("getPlayerStats done playerId={} seasons={} durationMs={}",
                playerId, result.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
        return PlayerProfileStatResponseDto.builder()
                .player(player)
                .statistics(result)
                .build();
    }

    /** 이전 시즌 조회에서 기록 없는 해(무소속, 장기 부상 등)를 건너뛰며 내려가 볼 최대 연도 수. */
    private static final int OLDER_SEASON_LOOKBACK = 3;

    /**
     * 시즌 스탯 모달의 "이전 시즌" 버튼용 조회. 기본 조회와 같은 /players?id&season 호출을 재사용한다.
     * 요청 시즌에 기록이 없으면 최대 OLDER_SEASON_LOOKBACK개 연도까지 한 해씩 내려가 처음 기록이 있는 시즌 하나를 반환한다.
     * 끝까지 없으면 프로필 fallback 호출 없이 빈 statistics를 반환한다(프런트가 이미 프로필을 갖고 있음).
     *
     * @param playerId 선수 고유 ID. 등번호와 구분한다.
     * @param season 탐색을 시작할 시즌 연도. 1990년부터 내년까지 지정할 수 있다. 요청 연도를 포함해 최대 3개 연도를
     *     거슬러 올라가며 실제로 찾은 시즌의 연도를 결과 키로 사용한다.
     */
    public PlayerProfileStatResponseDto getPlayerSeasonStats(long playerId, int season) {
        if (playerId == 0) throw new ApiException(ErrorCode.PLAYER_NOT_FOUND);
        if (season < 1990 || season > LocalDate.now().getYear() + 1) throw new ApiException(ErrorCode.INVALID_SEASON);

        Map<String, List<PlayerSeasonStatDto>> result = new LinkedHashMap<>();
        PlayerInfoDto player = null;
        // 예를 들어 2022년을 요청하고 2021년에만 기록이 있다면 응답 키는 2021이다.
        // 빈 해를 건너뛰되 첫 성공에서 멈춘다. 요청 연도를 1회로 세므로 탐색 폭이 3이면
        // 2022·2021·2020까지만 검사한다. 1990년 이전은 남은 횟수와 무관하게 제외한다.
        for (int s = season; s > season - OLDER_SEASON_LOOKBACK && s >= 1990; s--) {
            JsonNode response = apiClient.getPlayerStats(playerId, s);
            if (response == null || !response.isArray() || response.isEmpty()) continue;
            JsonNode item = response.get(0);
            player = buildPlayerInfo(item.path("player"), playerId);
            result.put(String.valueOf(s), buildSeasonStats(item.path("statistics")));
            break;
        }
        return PlayerProfileStatResponseDto.builder()
                .player(player)
                .statistics(result)
                .build();
    }

    // ──────────────────────────────────────────────
    // 선수 기본 정보
    // ──────────────────────────────────────────────

    //선수 프로필 빌더
    /**
     * 프로필과 시즌 통계에서 공통으로 표시할 선수 기본 정보를 만든다.
     *
     * @param playerNode 프로필 또는 시즌 통계 응답에서 꺼낸 player 객체
     * @param playerId CSV 이름과 사진을 찾을 때 쓸 선수 ID
     */
    private PlayerInfoDto buildPlayerInfo(JsonNode playerNode, long playerId) {
        String apiName      = playerNode.path("name").asText();
        String apiFirstname = playerNode.path("firstname").asText("");
        String apiLastname  = playerNode.path("lastname").asText("");
        String apiNationality = playerNode.path("nationality").asText(null);

        // name: name_ko_short → name_short(CSV) → API name
        String name = koResolver.resolvePlayerDisplayName(playerId, apiName);

        // fullName: name_ko_long → name_long(CSV) → API firstname + " " + lastname
        String nameKoLong = csvLoader.getPlayerNameKoLong(playerId);
        String nameLong   = csvLoader.getPlayerNameLong(playerId);
        String fullName;
        if (nameKoLong != null)      fullName = nameKoLong;
        else if (nameLong != null)   fullName = nameLong;
        else fullName = (apiFirstname + " " + apiLastname).strip();

        // nationality: players.csv 값 우선 → teams.csv 한글명 조회 → CSV 영문 → API 값
        String csvNationality   = csvLoader.getPlayerNationality(playerId);
        String canonicalEnglish = csvNationality != null ? csvNationality : apiNationality;
        String nationalityKo    = canonicalEnglish != null ? csvLoader.getTeamNameKoByName(canonicalEnglish) : null;
        String nationality      = nationalityKo != null ? nationalityKo : canonicalEnglish;

        JsonNode birthNode = playerNode.path("birth");
        // birth.country: nationality와 동일하게 teams.csv 한글명 조회 후 fallback
        String birthCountryApi = nullableStr(birthNode.path("country"));
        String birthCountryKo  = birthCountryApi != null ? csvLoader.getTeamNameKoByName(birthCountryApi) : null;
        String birthCountry    = birthCountryKo != null ? birthCountryKo : birthCountryApi;

        return PlayerInfoDto.builder()
                .id(playerNode.path("id").asLong())
                .name(name)
                .fullName(fullName)
                .age(playerNode.path("age").asInt())
                .birth(PlayerBirthDto.builder()
                        .date(nullableStr(birthNode.path("date")))
                        .place(nullableStr(birthNode.path("place")))
                        .country(birthCountry)
                        .build())
                .nationality(nationality)
                .height(nullableStr(playerNode.path("height")))
                .weight(nullableStr(playerNode.path("weight")))
                .photoUrl(koResolver.toMediaCdnUrl(playerNode.path("photo").asText(null)))
                .build();
    }

    // ──────────────────────────────────────────────
    // 대회별 스탯 목록
    // ──────────────────────────────────────────────

    /**
     * 통계 배열을 DTO 리스트로 변환. 친선경기(Friendlies)는 맨 뒤로 정렬.
     */
    private List<PlayerSeasonStatDto> buildSeasonStats(JsonNode statsNode) {
        List<PlayerSeasonStatDto> officialGames = new ArrayList<>();
        List<PlayerSeasonStatDto> friendlies = new ArrayList<>();
        if (!statsNode.isArray()) return officialGames;

        for (JsonNode stat : statsNode) {
            // 친선경기 판별은 API 원문 이름 기준 (한글 변환 전)
            Integer leagueId     = nullableInt(stat.path("league").path("id"));
            String apiLeagueName = stat.path("league").path("name").asText("");

            if (isFriendlyLeague(leagueId, apiLeagueName)) {
                friendlies.add(buildSeasonStatEntry(stat));
            } else {
                officialGames.add(buildSeasonStatEntry(stat));
            }
        }

        //리그 id 순으로 정렬
        // 리그 ID 하나로 전체를 정렬하면 낮은 ID의 친선전이 공식전 사이로 들어간다.
        // 두 묶음을 따로 정렬한 뒤 이어 붙여 공식전 우선 순서를 유지한다. 같은 대회의
        // 서로 다른 소속팀 기록은 합산하지 않으므로 이적 전후 행이 각각 남는다.
        officialGames.sort(Comparator.comparingInt(this::leagueSortId));
        friendlies.sort(Comparator.comparingInt(this::leagueSortId));

        officialGames.addAll(friendlies);
        return officialGames;
    }

    //스탯 부문별 빌더
    private PlayerSeasonStatDto buildSeasonStatEntry(JsonNode stat) {
        // team
        JsonNode teamNode   = stat.path("team");
        long teamId         = teamNode.path("id").asLong();
        String apiTeamName  = teamNode.path("name").asText();

        // league
        JsonNode leagueNode  = stat.path("league");
        Integer leagueId     = nullableInt(leagueNode.path("id"));
        int responseLeagueId = leagueId != null ? leagueId : 0;
        String apiLeagueName = leagueNode.path("name").asText("");

        // stat section nodes
        JsonNode games      = stat.path("games");
        JsonNode substitutes = stat.path("substitutes");
        JsonNode shots      = stat.path("shots");
        JsonNode goals      = stat.path("goals");
        JsonNode passes     = stat.path("passes");
        JsonNode tackles    = stat.path("tackles");
        JsonNode duels      = stat.path("duels");
        JsonNode dribbles   = stat.path("dribbles");
        JsonNode fouls      = stat.path("fouls");
        JsonNode cards      = stat.path("cards");
        JsonNode penalty    = stat.path("penalty");

        return PlayerSeasonStatDto.builder()
                .team(StatTeamDto.builder()
                        .id(teamId)
                        .name(koResolver.resolveTeamName(teamId, apiTeamName))
                        .logo(koResolver.resolveLogoUrl(teamId, teamNode.path("logo").asText(null), apiTeamName))
                        .build())
                .league(StatLeagueDto.builder()
                        .id(responseLeagueId)
                        .name(koResolver.resolveLeagueName(leagueId, apiLeagueName))
                        .logo(koResolver.resolveLeagueLogoUrl(leagueId, leagueNode.path("logo").asText(null)))
                        .season(leagueNode.path("season").asInt())
                        .build())
                .games(StatGamesDto.builder()
                        .appearences(nullableInt(games.path("appearences")))
                        .lineups(nullableInt(games.path("lineups")))
                        .minutes(nullableInt(games.path("minutes")))
                        .number(nullableInt(games.path("number")))
                        .position(games.path("position").asText(null))
                        .rating(games.path("rating").isNull() ? null : games.path("rating").asText())
                        .captain(games.path("captain").asBoolean(false))
                        .build())
                .substitutes(StatSubstitutesDto.builder()
                        .in(nullableInt(substitutes.path("in")))
                        .out(nullableInt(substitutes.path("out")))
                        .bench(nullableInt(substitutes.path("bench")))
                        .build())
                .shots(StatShotsDto.builder()
                        .total(nullableInt(shots.path("total")))
                        .on(nullableInt(shots.path("on")))
                        .build())
                .goals(StatGoalsDto.builder()
                        .total(nullableInt(goals.path("total")))
                        .conceded(nullableInt(goals.path("conceded")))
                        .assists(nullableInt(goals.path("assists")))
                        .saves(nullableInt(goals.path("saves")))
                        .build())
                .passes(StatPassesDto.builder()
                        .total(nullableInt(passes.path("total")))
                        .key(nullableInt(passes.path("key")))
                        .accuracy(nullableInt(passes.path("accuracy")))
                        .build())
                .tackles(StatTacklesDto.builder()
                        .total(nullableInt(tackles.path("total")))
                        .blocks(nullableInt(tackles.path("blocks")))
                        .interceptions(nullableInt(tackles.path("interceptions")))
                        .build())
                .duels(StatDuelsDto.builder()
                        .total(nullableInt(duels.path("total")))
                        .won(nullableInt(duels.path("won")))
                        .build())
                .dribbles(StatDribblesDto.builder()
                        .attempts(nullableInt(dribbles.path("attempts")))
                        .success(nullableInt(dribbles.path("success")))
                        .past(nullableInt(dribbles.path("past")))
                        .build())
                .fouls(StatFoulsDto.builder()
                        .drawn(nullableInt(fouls.path("drawn")))
                        .committed(nullableInt(fouls.path("committed")))
                        .build())
                .cards(StatCardsDto.builder()
                        .yellow(nullableInt(cards.path("yellow")))
                        .yellowred(nullableInt(cards.path("yellowred")))
                        .red(nullableInt(cards.path("red")))
                        .build())
                .penalty(StatPenaltyDto.builder()
                        .won(nullableInt(penalty.path("won")))
                        .committed(nullableInt(penalty.path("commited")))  // API 원문 오타: "commited"
                        .scored(nullableInt(penalty.path("scored")))
                        .missed(nullableInt(penalty.path("missed")))
                        .saved(nullableInt(penalty.path("saved")))
                        .build())
                .build();
    }

    private final List<Integer> FRIENDLIES_LEAGUES = List.of(10,666,667);
    /**
     * 대회 ID가 친선 대회 목록에 있거나 원문 이름에 대소문자 구분 없이 friend가 포함되면 친선전으로 분류한다.
     *
     * @param leagueId 대회 ID. 값이 없어도 원문 이름으로 친선 여부를 확인한다.
     * @param apiLeagueName 한글로 바꾸기 전 대회명. 대소문자 구분 없이 friend가 들어 있는지 검사한다.
     */
    // 대회 이름의 번역 상태에 따라 분류가 바뀌지 않도록 API의 영문 원문을 비교한다.
    private boolean isFriendlyLeague(Integer leagueId, String apiLeagueName) {
        if (leagueId != null && FRIENDLIES_LEAGUES.contains(leagueId)) return true;
        return apiLeagueName != null && apiLeagueName.toLowerCase().contains("friend");
    }

    private int leagueSortId(PlayerSeasonStatDto stat) {
        if (stat == null || stat.getLeague() == null || stat.getLeague().getId() == null) return Integer.MAX_VALUE;
        int leagueId = stat.getLeague().getId();
        return leagueId == 0 ? Integer.MAX_VALUE : leagueId;
    }

    // ──────────────────────────────────────────────
    // 기타 유틸
    // ──────────────────────────────────────────────

    private Integer nullableInt(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        return node.asInt();
    }

    private String nullableStr(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        String v = node.asText();
        return v.isEmpty() ? null : v;
    }
}
