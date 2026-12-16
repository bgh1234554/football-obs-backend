package com.github.baek.footballobsbackend.error;

import java.time.Instant;

/** 클라이언트가 오류를 구분할 코드와 사용자용 메시지, 요청 경로와 발생 시각을 함께 전달한다. */
public record ErrorResult(String code, String message, Integer status, String path, Instant timestamp) {
}
