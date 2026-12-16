package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 상대에게 당한 반칙과 선수가 범한 반칙을 구분한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatFoulsDto {
    private Integer drawn;      // null 가능
    private Integer committed;  // null 가능
}
