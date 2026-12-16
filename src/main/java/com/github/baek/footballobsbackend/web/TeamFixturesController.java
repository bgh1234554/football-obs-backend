package com.github.baek.footballobsbackend.web;

import com.github.baek.footballobsbackend.dto.fixtures.TeamFixturesResponseDto;
import com.github.baek.footballobsbackend.error.ErrorResult;
import com.github.baek.footballobsbackend.service.TeamFixturesService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.Instant;

/**
 * 팀별 최근·예정 경기 패널의 두 조회 경로를 제공한다.
 * 같은 teamId 검증을 거치며 조회 방향만 다르다. 경기 상세의 지난 명단 조회와는 별개다.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/fixtures")
public class TeamFixturesController {
    private final TeamFixturesService service;

    @GetMapping("/last")
    public ResponseEntity<TeamFixturesResponseDto> getLast(@RequestParam("teamId") long teamId) {
        return getFixtures(teamId, false);
    }

    @GetMapping("/next")
    public ResponseEntity<TeamFixturesResponseDto> getNext(@RequestParam("teamId") long teamId) {
        return getFixtures(teamId, true);
    }

    /**
     * 최근 경기와 예정 경기 요청을 같은 서비스에 전달한다.
     *
     * @param teamId 일정을 조회할 팀의 ID. 홈과 원정으로 참가한 경기를 모두 포함한다.
     * @param upcoming {@code true}면 앞으로 열릴 6경기, {@code false}면 최근 6경기를 조회한다.
     */
    private ResponseEntity<TeamFixturesResponseDto> getFixtures(long teamId, boolean upcoming) {
        if (teamId <= 0) throw new IllegalArgumentException("teamId는 양의 정수여야 합니다.");
        return ResponseEntity.ok()
                .body(service.getTeamFixtures(teamId, upcoming));
    }

    // 새 조회 API의 누락/형식 오류만 400으로 처리한다.
    // 값이 빠지거나 숫자로 변환되지 않은 경우와 양수가 아닌 경우를 같은 오류 형식으로 반환한다.
    @ExceptionHandler({ServletRequestBindingException.class, MethodArgumentTypeMismatchException.class,
            IllegalArgumentException.class})
    public ResponseEntity<ErrorResult> invalidTeamId(Exception exception, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(new ErrorResult("INVALID_TEAM_ID",
                "teamId는 필수이며 양의 정수여야 합니다.", 400, request.getRequestURI(), Instant.now()));
    }
}
