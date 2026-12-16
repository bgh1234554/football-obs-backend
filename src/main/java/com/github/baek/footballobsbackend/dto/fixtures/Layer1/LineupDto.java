package com.github.baek.footballobsbackend.dto.fixtures.Layer1;

import com.github.baek.footballobsbackend.dto.fixtures.Layer1.Layer2.CoachDto;
import com.github.baek.footballobsbackend.dto.fixtures.Layer1.Layer2.PlayerDto;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 한 팀의 화면 표시용 명단이다. previousFixture가 있으면 선발은 지난 경기 자료이며 벤치의 출처는 includesSubstitutes로 구분한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LineupDto {
    private String formation;
    private List<PlayerDto> startXi;
    private List<PlayerDto> substitutes;
    private CoachDto coach;

    // 공식 선발이 있으면 null이고, 직전 경기 선발을 사용할 때만 출처와 기록을 함께 전달한다.
    private PreviousFixtureDto previousFixture;
}
