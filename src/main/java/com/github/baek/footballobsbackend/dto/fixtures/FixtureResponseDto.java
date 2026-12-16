package com.github.baek.footballobsbackend.dto.fixtures;

import com.github.baek.footballobsbackend.dto.fixtures.Layer1.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 경기 상세 응답의 최상위 객체다. 양 팀이 공유하는 현재 경기 기록과 팀별 명단·결장 정보를 구분한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FixtureResponseDto {
    private MatchInfoDto matchInfo;
    private List<EventDto> events;
    private List<TeamStatsDto> teamStats;
    private LineupDto homeLineup;
    private LineupDto awayLineup;
    private List<PlayerStatsDto> playerStats;
    private List<InjuryDto> homeInjuries;   // 홈팀 부상/결장 선수
    private List<InjuryDto> awayInjuries;   // 원정팀 부상/결장 선수
}
