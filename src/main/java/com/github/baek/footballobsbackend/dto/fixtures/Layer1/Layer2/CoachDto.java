package com.github.baek.footballobsbackend.dto.fixtures.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 감독 이름의 짧은 표기와 긴 표기를 선수 정보와 분리해 명단에 연결한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CoachDto {
    private long coachId;
    private String name;    // 한글 우선, 없으면 영문
    private String nameKoLong; // 한글 풀네임. coaches.csv에 있을 때만 제공
}
