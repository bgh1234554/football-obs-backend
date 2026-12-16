package com.github.baek.footballobsbackend.error;

import java.time.Instant;

public record ErrorResult(String code, String message, Integer status, String path, Instant timestamp) {
}
