package com.github.baek.footballobsbackend.error;

import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.http.HttpStatus;

/** 오류 종류별 HTTP 상태와 기본 안내 문구를 한곳에서 관리한다. */
@AllArgsConstructor
@Getter
public enum ErrorCode {
    FIXTURE_NOT_FOUND(HttpStatus.NOT_FOUND,"해당 ID에 대한 일정 정보를 찾을 수 없습니다."),
    INVALID_PLAYER_SEARCH(HttpStatus.BAD_REQUEST,"선수 ID는 양의 정수, 이름은 4~128자, 페이지는 1 이상이어야 합니다."),
    INVALID_SEASON(HttpStatus.BAD_REQUEST,"시즌은 1990년부터 내년까지의 연도여야 합니다."),
    PLAYER_NOT_FOUND(HttpStatus.NOT_FOUND,"해당 선수를 찾을 수 없습니다."),
    STAT_NOT_AVAILABLE(HttpStatus.NOT_FOUND,"해당 선수에 대한 스탯이 제공되지 않습니다."),
    H2H_NOT_AVAILABLE(HttpStatus.NOT_FOUND,"해당 경기에 대한 상대 전적 스탯이 없거나 제공되지 않습니다."),
    RATE_LIMIT_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS,"요청이 너무 많습니다. 잠시 후 다시 시도해주세요."),
    // 백엔드가 CDN 연결·읽기 중 시간 초과를 감지하거나 CDN 자체에서 HTTP 504를 받으면 반환한다.
    UPSTREAM_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT,"축구 데이터 제공처와의 통신 시간이 초과되었습니다. 잠시 후 다시 시도해주세요."),
    // CDN을 통해 받은 나머지 4xx·5xx 응답은 외부 데이터 조회 실패로 분류한다.
    UPSTREAM_API_ERROR(HttpStatus.BAD_GATEWAY,"축구 데이터 제공처(API-Football)에 일시적인 오류가 발생했습니다. 잠시 후 다시 시도해주세요.");
    private final HttpStatus status;
    private final String message;
}
