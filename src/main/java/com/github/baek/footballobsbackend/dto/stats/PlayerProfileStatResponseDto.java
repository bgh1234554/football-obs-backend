package com.github.baek.footballobsbackend.dto.stats;

import com.github.baek.footballobsbackend.dto.stats.Layer1.PlayerInfoDto;
import com.github.baek.footballobsbackend.dto.stats.Layer1.PlayerSeasonStatDto;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/** 선수 한 명의 기본 정보와 팀·대회별 시즌 기록 목록을 묶는다. 이적한 선수는 같은 시즌에도 기록이 여러 건일 수 있다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PlayerProfileStatResponseDto {
    private PlayerInfoDto player; //선수 프로필
    private Map<String, List<PlayerSeasonStatDto>> statistics; //선수의 시즌 별 대회 스탯
}
