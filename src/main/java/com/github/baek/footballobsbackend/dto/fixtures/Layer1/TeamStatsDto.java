package com.github.baek.footballobsbackend.dto.fixtures.Layer1;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 한 경기에서 한 팀이 기록한 팀 통계다. 원본의 항목별 통계를 화면에서 사용할 필드로 변환해 전달한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TeamStatsDto {
    private long teamId;
    private String side;            // "home" | "away"

    private Integer shotsOnGoal;
    private Integer shotsOffGoal;
    private Integer totalShots;
    private Integer blockedShots;
    private Integer shotsInsidebox;
    private Integer shotsOutsidebox;

    private Integer fouls;
    private Integer freeKicks;
    private Integer cornerKicks;
    private Integer offsides;
    private String ballPossession;  // "31%"

    private Integer yellowCards;
    private Integer redCards;
    private Integer goalkeeperSaves;

    private Integer totalPasses;
    private Integer passesAccurate;
    private String passesPercent;   // "60%"

    private String expectedGoals;
    private String goalsPrevented;
}
