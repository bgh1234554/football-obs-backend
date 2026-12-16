package com.github.baek.footballobsbackend.dto.fixtures.Layer1;

import java.util.List;

/** 선발과 교체 선수는 LineupDto에 한 번만 담고, 이 객체에는 지난 경기의 기록만 담는다. */
public record PreviousFixtureDto(
        long fixtureId,
        boolean includesSubstitutes,
        List<EventDto> events,
        List<PlayerStat> playerStats
) {
    // ID가 없는 선수는 이름과 등번호, 포지션으로 평점을 연결한다.
    public record PlayerStat(long playerId, String playerName, String playerNameKoLong,
                             int number, String position, String rating, boolean captain) {
        public static PlayerStat from(PlayerStatsDto player) {
            return new PlayerStat(player.getPlayerId(), player.getPlayerName(), player.getPlayerNameKoLong(),
                    player.getNumber(), player.getPosition(), player.getRating(), player.isCaptain());
        }
    }
}
