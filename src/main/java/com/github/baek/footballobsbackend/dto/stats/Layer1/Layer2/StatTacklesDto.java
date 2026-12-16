package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 태클 수와 슈팅 차단, 가로채기는 서로 다른 수비 지표로 유지한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatTacklesDto {
    private Integer total;          // null 가능
    private Integer blocks;         // null 가능
    private Integer interceptions;  // null 가능
}
