package com.github.baek.footballobsbackend.dto.stats.Layer1;

import com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 선수의 한 팀·대회 조합에 해당하는 시즌 통계다. 출전과 교체, 공격과 수비 등 원본의 통계 구분을 유지한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PlayerSeasonStatDto {
    private StatTeamDto team;
    private StatLeagueDto league;
    private StatGamesDto games;
    private StatSubstitutesDto substitutes;
    private StatShotsDto shots;
    private StatGoalsDto goals;
    private StatPassesDto passes;
    private StatTacklesDto tackles;
    private StatDuelsDto duels;
    private StatDribblesDto dribbles;
    private StatFoulsDto fouls;
    private StatCardsDto cards;
    private StatPenaltyDto penalty;
}
