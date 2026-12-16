package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 교체 투입, 교체 아웃, 벤치 등록 횟수는 서로 다른 집계이므로 각각 전달한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatSubstitutesDto {
    private Integer in;
    private Integer out;   // null 가능
    private Integer bench; // null 가능
}
