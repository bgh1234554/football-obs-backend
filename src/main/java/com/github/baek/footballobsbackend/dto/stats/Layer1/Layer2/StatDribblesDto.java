package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 드리블 시도와 성공 횟수, 상대 드리블에 돌파당한 횟수를 구분한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatDribblesDto {
    private Integer attempts;
    private Integer success;  // null 가능
    private Integer past;     // null 가능 (상대가 나를 드리블한 횟수)
}
