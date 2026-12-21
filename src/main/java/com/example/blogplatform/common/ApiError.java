package com.example.blogplatform.common;

import java.time.Instant;

public record ApiError(String code, String message, Object details, Instant timestamp) {

    public static ApiError of(String code, String message, Object details) {
        return new ApiError(code, message, details, Instant.now());
    }
}
