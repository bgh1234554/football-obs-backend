package com.github.baek.footballobsbackend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.baek.footballobsbackend.client.ApiFootballClient;
import com.github.baek.footballobsbackend.dto.hth.HthMatchDto;
import com.github.baek.footballobsbackend.dto.hth.HthResponseDto;
import com.github.baek.footballobsbackend.error.ApiException;
import com.github.baek.footballobsbackend.error.ErrorCode;
import com.github.baek.footballobsbackend.util.KoResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 두 팀 간 상대 전적(Head-to-Head)을 조립 서비스.
 *
 * [전체 흐름]
 * 1. ApiFootballClient → JsonNode 배열 (BunnyCDN 경유 /fixtures/headtohead 호출)
 * 2. KoResolver → 한글 이름 / CDN URL 적용
 * 3. 각 경기 항목을 HthMatchDto로 변환 후 HthResponseDto로 반환
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HeadtoheadService {

    private final ApiFootballClient apiClient;
    private final KoResolver koResolver;

    // ──────────────────────────────────────────────
    // Public API
    // ──────────────────────────────────────────────

    /**
     * 두 팀 ID를 받아 상대 전적 목록을 반환.
     * 최신 경기가 앞으로 오도록 date 내림차순 정렬.
     *
     * @param teamA 맞대결을 조회할 첫 번째 팀 ID
     * @param teamB 두 번째 팀 ID. 각 경기의 홈·원정은 당시 기록을 따른다.
     */
    public HthResponseDto getHeadtoHead(long teamA, long teamB) {
        // DEBUG 시작/종료 로그. 자세한 설계는 docs/logging.md.
        log.debug("getHeadtoHead start teamA={} teamB={}", teamA, teamB);
        long startedAt = System.nanoTime();

        JsonNode entries = apiClient.getHeadtoHeadRecord(teamA, teamB);
        // 응답 모양에 따라 두 경로의 결과가 다르다. 배열 자체가 없으면 여기서 빈 목록을 반환한다.
        // 정상 배열이지만 원소가 0개라면 아래의 H2H_NOT_AVAILABLE 처리까지 진행한다.
        // 둘을 한 조건으로 합치면 호출자가 받는 응답이 달라진다.
        if (entries == null || !entries.isArray()) {
            log.debug("getHeadtoHead done teamA={} teamB={} matches=0 durationMs={}",
                    teamA, teamB, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            return HthResponseDto.builder().matches(List.of()).build();
        }

        List<HthMatchDto> matches = new ArrayList<>();
        for (JsonNode entry : entries) {
            matches.add(buildMatch(entry));
        }
        matches.sort(Comparator.comparing(HthMatchDto::getDate).reversed());

        HthResponseDto result = HthResponseDto.builder().matches(matches).build();
        if(result.getMatches().isEmpty()){
            log.debug("getHeadtoHead done teamA={} teamB={} matches=0 durationMs={}",
                    teamA, teamB, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            throw new ApiException(ErrorCode.H2H_NOT_AVAILABLE);
        }

        log.debug("getHeadtoHead done teamA={} teamB={} matches={} durationMs={}",
                teamA, teamB, result.getMatches().size(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
        return result;
    }

    // ──────────────────────────────────────────────
    // 경기 항목 조립
    // ──────────────────────────────────────────────

    private HthMatchDto buildMatch(JsonNode entry) {
        JsonNode fixture   = entry.path("fixture");
        JsonNode league    = entry.path("league");
        JsonNode goals     = entry.path("goals");
        JsonNode score     = entry.path("score");
        JsonNode teamsNode = entry.path("teams");

        // 1. 리그 이름/로고 한글화
        long leagueId        = league.path("id").asLong();
        String leagueApiName = league.path("name").asText();

        // 2. 홈/원정 팀 파싱
        // teamA와 teamB는 어떤 두 팀을 조회할지 정하는 조건이다. 과거 맞대결에서는
        // 지금의 홈팀이 원정이었을 수 있어 각 경기의 teams에 있는 순서를 그대로 사용한다.
        JsonNode homeTeam  = teamsNode.path("home");
        JsonNode awayTeam  = teamsNode.path("away");
        long homeTeamId    = homeTeam.path("id").asLong();
        long awayTeamId    = awayTeam.path("id").asLong();
        String homeApiName = homeTeam.path("name").asText();
        String awayApiName = awayTeam.path("name").asText();

        // 3. 경기장 이름/도시 한글화
        JsonNode venueNode = fixture.path("venue");

        // 4. 페널티 슛아웃 점수 추출 — null이면 PSO 없는 경기
        // 예를 들어 연장 종료 1대1, 승부차기 4대3이면 goals와 penalty를 각각 유지한다.
        // 두 값을 더해 5대4로 만들면 실제 경기 득점과 승부차기 성공 횟수를 구분할 수 없다.
        JsonNode penaltyNode     = score.path("penalty");
        Integer homePenaltyScore = penaltyNode.path("home").isNull() ? null : penaltyNode.path("home").asInt();
        Integer awayPenaltyScore = penaltyNode.path("away").isNull() ? null : penaltyNode.path("away").asInt();

        // 5. DTO 조립
        return HthMatchDto.builder()
                .fixtureId(fixture.path("id").asLong())
                .date(fixture.path("date").asText(null))
                .leagueName(koResolver.resolveLeagueName(leagueId, leagueApiName))
                .leagueLogoUrl(koResolver.resolveLeagueLogoUrl((int) leagueId, league.path("logo").asText()))
                .season(league.path("season").asInt())
                .leagueRound(league.path("round").asText(null))
                .refereeName(koResolver.buildRefereeName(fixture.path("referee").asText(null)))
                .venueName(koResolver.resolveVenueName(venueNode))
                .venueCity(koResolver.resolveVenueCity(venueNode))
                .homeTeamId(homeTeamId)
                .homeTeamName(koResolver.resolveTeamName(homeTeamId, homeApiName))
                .homeTeamLogo(koResolver.resolveLogoUrl(homeTeamId, homeTeam.path("logo").asText(), homeApiName))
                .homeScore(goals.path("home").asInt())
                .homePenaltyScore(homePenaltyScore)
                .awayTeamId(awayTeamId)
                .awayTeamName(koResolver.resolveTeamName(awayTeamId, awayApiName))
                .awayTeamLogo(koResolver.resolveLogoUrl(awayTeamId, awayTeam.path("logo").asText(), awayApiName))
                .awayScore(goals.path("away").asInt())
                .awayPenaltyScore(awayPenaltyScore)
                .build();
    }
}
