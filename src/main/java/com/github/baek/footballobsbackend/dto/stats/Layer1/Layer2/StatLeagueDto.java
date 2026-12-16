package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 대회와 시즌을 함께 식별한다. 같은 대회라도 시즌이 바뀌면 별도의 기록으로 표시한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatLeagueDto {
    private Integer id;    // API 리그 id가 없으면 0
    private String name;   // 한글 우선 (leagues.csv league_name_ko), 없으면 API 영문
    private String logo;   // leagues.csv 커스텀 URL 우선, 없으면 API URL CDN 치환
    private int season;
}
