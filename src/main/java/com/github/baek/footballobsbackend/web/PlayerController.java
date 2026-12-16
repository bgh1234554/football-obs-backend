package com.github.baek.footballobsbackend.web;

import com.github.baek.footballobsbackend.dto.stats.PlayerProfileStatResponseDto;
import com.github.baek.footballobsbackend.service.PlayerService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;
import com.github.baek.footballobsbackend.dto.search.PlayerSearchResponseDto;

import java.util.concurrent.TimeUnit;

/**
 * 선수 데이터 관련 API 엔드포인트를 제공하는 컨트롤러.
 *
 * [엔드포인트 목록]
 * GET /api/playerStats/{playerId} — 선수 대회 별 스탯
 *
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api")
public class PlayerController {

    private final PlayerService playerService;

    /**
     * 숫자는 ID, 나머지는 영문 이름 검색. 원본 한 페이지(최대 250명)만 반환한다.
     *
     * @param query 선수 ID 또는 검색할 이름. 숫자만 입력하면 ID로 해석하며 이름은 최소 4자여야 한다.
     * @param page 1부터 시작하는 페이지 번호. ID 검색은 유효한 번호를 받아도 첫 페이지만 조회한다.
     */
    @GetMapping("/players/search")
    public ResponseEntity<PlayerSearchResponseDto> search(
            @RequestParam(name = "query", defaultValue = "") String query,
            @RequestParam(name = "page", defaultValue = "1") String page) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS))
                .body(playerService.searchPlayers(query, page));
    }

    /**
     * 선수 통계 창의 첫 조회와 이전 시즌 조회를 처리한다. 시즌 연도별로 대회 기록을 묶고 친선전은 마지막에 배치한다.
     *
     * @param playerId 선수 고유 ID. 등번호와 구분한다.
     * @param season 생략하면 서버 날짜 기준으로 올해와 작년을 조회하고 1~6월에는 재작년도 포함한다.
     *     이전 시즌 버튼에서 연도를 지정하면 그해부터 최대 세 해를 거슬러 올라가 처음 찾은 한 시즌만 반환한다.
     *     예를 들어 2022년을 요청해 2021년 기록을 찾았다면 통계의 키도 2021이다.
     * @return 연도별 선수 통계. 이전 시즌 탐색 범위에 자료가 없으면 빈 통계로 정상 응답한다.
     */
    @GetMapping("/playerStats/{playerId}")
    public ResponseEntity<PlayerProfileStatResponseDto> getStats(@PathVariable("playerId") long playerId,
                                                                 @RequestParam(name = "season", required = false) Integer season) {
        PlayerProfileStatResponseDto dto = season == null
                ? playerService.getPlayerStats(playerId)
                : playerService.getPlayerSeasonStats(playerId, season);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(12, TimeUnit.HOURS))
                .body(dto);
    }
}
