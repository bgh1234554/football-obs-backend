package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 시즌 출전 횟수, 선발 횟수와 누적 출전 시간을 구분한다. appearences는 원본 API의 필드 철자를 따른다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatGamesDto {
    private Integer appearences;
    private Integer lineups;
    private Integer minutes;
    private Integer number;    // null 가능 (일부 대회에서 미제공)
    private String position;
    private String rating;     // "7.46" 등 소수점 문자열
    private boolean captain;
}
