package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 패스 시도 수와 키 패스 수를 구분하고 원본 accuracy 값을 함께 전달한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatPassesDto {
    private Integer total;
    private Integer key;       // null 가능
    private Integer accuracy;  // null 가능 (패스 성공률 %)
}
