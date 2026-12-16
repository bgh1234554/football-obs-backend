package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 전체 슈팅 수와 그중 골문을 향한 유효 슈팅 수를 담는다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatShotsDto {
    private Integer total;
    private Integer on;    // 유효 슈팅
}
