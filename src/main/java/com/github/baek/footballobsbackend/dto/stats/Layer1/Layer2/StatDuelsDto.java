package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 전체 경합 수와 그중 승리한 횟수를 전달한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatDuelsDto {
    private Integer total;
    private Integer won;    // null 가능
}
