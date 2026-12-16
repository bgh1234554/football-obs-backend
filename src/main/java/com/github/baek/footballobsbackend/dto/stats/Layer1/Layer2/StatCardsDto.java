package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 경고 누적에 의한 퇴장과 직접 퇴장을 구분할 수 있도록 yellowred와 red를 따로 유지한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatCardsDto {
    private Integer yellow;     // null 가능
    private Integer yellowred;  // null 가능 (경고 누적 퇴장)
    private Integer red;        // null 가능
}
