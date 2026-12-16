package com.github.baek.footballobsbackend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.baek.footballobsbackend.client.ApiFootballClient;
import com.github.baek.footballobsbackend.dto.fixtures.TeamFixtureDto;
import com.github.baek.footballobsbackend.dto.fixtures.TeamFixturesResponseDto;
import com.github.baek.footballobsbackend.error.ApiException;
import com.github.baek.footballobsbackend.error.ErrorCode;
import com.github.baek.footballobsbackend.util.KoResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 팀 일정 패널에 필요한 경기 시각, 팀 표기와 점수만 추려 조회 방향에 맞게 정렬한다. */
@Service
@RequiredArgsConstructor
public class TeamFixturesService {
    private final ApiFootballClient apiClient;
    private final KoResolver koResolver;

    /**
     * 홈과 원정 일정을 합쳐 킥오프 순으로 정렬한다.
     *
     * @param teamId 일정을 조회할 팀의 ID. 홈과 원정으로 참가한 경기를 모두 포함한다.
     * @param upcoming {@code true}면 가까운 예정 경기부터, {@code false}면 최근 경기부터 최대 6건을 반환한다.
     */
    public TeamFixturesResponseDto getTeamFixtures(long teamId, boolean upcoming) {
        JsonNode entries = apiClient.getTeamFixtures(teamId, upcoming);
        if (entries == null || !entries.isArray()) {
            throw new ApiException(ErrorCode.UPSTREAM_API_ERROR);
        }
        List<TeamFixtureDto> matches = new ArrayList<>();
        entries.forEach(entry -> matches.add(buildMatch(entry)));
        // 서로 다른 시차로 들어온 일정을 같은 시각 기준으로 비교한다.
        // 최근 경기는 최신순, 예정 경기는 가까운 순이며 날짜가 없는 행은 양쪽 모두 맨 뒤로 보낸다.
        // 예를 들어 18시(+09:00)는 같은 날 10시(UTC)보다 한 시간 이르다.
        // 문자열 대신 Instant를 비교하고, 정렬 방향은 날짜가 있는 값에만 적용한다.
        // nullsLast를 씌운 뒤 전체를 뒤집으면 날짜 미정 경기가 최근 6경기의 앞자리를 차지한다.
        Comparator<TeamFixtureDto> byDate = Comparator.comparing(
                match -> match.getDate() == null ? null : OffsetDateTime.parse(match.getDate()).toInstant(),
                Comparator.nullsLast(upcoming ? Comparator.<Instant>naturalOrder() : Comparator.<Instant>reverseOrder()));
        return new TeamFixturesResponseDto(teamId, matches.stream().sorted(byDate).limit(6).toList());
    }

    // 조회한 팀이 매번 홈인 것은 아니다. 각 행의 홈·원정 ID로 이름과 로고를 찾고,
    // 같은 방향의 점수를 짝지어 원정 경기에서도 상대 득점과 내 팀 득점이 뒤바뀌지 않게 한다.
    private TeamFixtureDto buildMatch(JsonNode entry) {
        JsonNode fixture = entry.path("fixture");
        JsonNode home = entry.path("teams").path("home");
        JsonNode away = entry.path("teams").path("away");
        long homeId = home.path("id").asLong();
        long awayId = away.path("id").asLong();
        String homeName = home.path("name").asText(null);
        String awayName = away.path("name").asText(null);
        JsonNode goals = entry.path("goals");
        // 승부차기 결과를 별도 필드에 담아 연장전까지의 득점과 합산하지 않는다.
        JsonNode penalty = entry.path("score").path("penalty");
        return TeamFixtureDto.builder()
                .fixtureId(fixture.path("id").asLong())
                .date(fixture.path("date").asText(null))
                .status(fixture.path("status").path("short").asText(null))
                .homeTeamId(homeId)
                .homeTeamName(koResolver.resolveTeamName(homeId, homeName))
                .homeTeamNameShort(koResolver.resolveTeamNameShort(homeId, homeName))
                .homeTeamLogo(koResolver.resolveLogoUrl(homeId, home.path("logo").asText(null), homeName))
                .homeScore(nullableScore(goals.path("home")))
                .homePenaltyScore(nullableScore(penalty.path("home")))
                .awayTeamId(awayId)
                .awayTeamName(koResolver.resolveTeamName(awayId, awayName))
                .awayTeamNameShort(koResolver.resolveTeamNameShort(awayId, awayName))
                .awayTeamLogo(koResolver.resolveLogoUrl(awayId, away.path("logo").asText(null), awayName))
                .awayScore(nullableScore(goals.path("away")))
                .awayPenaltyScore(nullableScore(penalty.path("away")))
                .build();
    }

    // 경기 전의 미제공 점수와 실제 무득점인 0을 구분한다.
    private Integer nullableScore(JsonNode node) {
        return node.isNumber() ? node.intValue() : null;
    }
}
