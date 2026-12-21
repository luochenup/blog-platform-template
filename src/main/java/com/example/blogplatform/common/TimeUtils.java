package com.example.blogplatform.common;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

public final class TimeUtils {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public static final DateTimeFormatter FRONTMATTER_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private TimeUtils() {
    }

    public static String nowFrontmatter() {
        return LocalDateTime.now(ZONE).format(FRONTMATTER_DATE);
    }

    public static String formatFrontmatter(LocalDateTime dateTime) {
        return dateTime.format(FRONTMATTER_DATE);
    }

    public static Instant parseInstantOrNow(String value) {
        if (value == null || value.isBlank()) {
            return Instant.now();
        }
        try {
            return Instant.parse(value);
        } catch (Exception ignored) {
            return Instant.now();
        }
    }
}
