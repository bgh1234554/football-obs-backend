package com.github.baek.footballobsbackend.dto.fixtures.Layer1;

import java.util.List;

/** 선발과 교체 선수는 LineupDto에 한 번만 담고, 이 객체에는 지난 경기의 기록만 담는다. */
public record PreviousFixtureDto(
        long fixtureId,
        // false이면 벤치는 이번 경기 명단이므로 지난 경기의 평점과 교체 시각을 붙이지 않는다.
        boolean includesSubstitutes,
        List<EventDto> events,
        List<PlayerStat> playerStats
) {
    // ID가 없는 선수는 이름과 등번호, 포지션으로 평점을 연결한다.
    public record PlayerStat(long playerId, String playerName, String playerNameKoLong,
                             int number, String position, String rating, boolean captain) {
        // 지난 경기 선발 표시에는 개인 통계 전체가 필요하지 않아 식별 정보·평점·주장 여부만 남긴다.
        public static PlayerStat from(PlayerStatsDto player) {
            return new PlayerStat(player.getPlayerId(), player.getPlayerName(), player.getPlayerNameKoLong(),
                    player.getNumber(), player.getPosition(), player.getRating(), player.isCaptain());
        }
    }
}
