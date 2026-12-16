package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 시즌 기록이 쌓인 당시 소속 팀을 나타낸다. 현재 소속 팀과 다를 수 있다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StatTeamDto {
    private long id;
    private String name;
    private String logo;    // media CDN URL
}
