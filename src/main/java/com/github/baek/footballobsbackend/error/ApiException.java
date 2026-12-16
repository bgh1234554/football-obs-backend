package com.github.baek.footballobsbackend.error;

import lombok.Getter;

/** 서비스에서 선택한 오류 코드를 전역 예외 처리기에 전달한다. 호출부에서 별도 설명이 필요하면 메시지만 재정의한다. */
@Getter
public class ApiException extends RuntimeException {
    private final ErrorCode errorCode;
    public ApiException(ErrorCode code){ super(code.getMessage()); this.errorCode = code; }
    public ApiException(ErrorCode code, String message){ super(message); this.errorCode = code; }
}
