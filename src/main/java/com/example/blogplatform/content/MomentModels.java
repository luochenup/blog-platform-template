package com.example.blogplatform.content;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Request and response shapes for the 说说 (life moments) API.
 * Data lives in the external blog workspace under content/novel/*.md,
 * which backs the blog's /novel page (Nuxt Content collection "novel").
 */
public final class MomentModels {

    private MomentModels() {
    }

    public record MomentRequest(
            @Size(max = 80, message = "标题不能超过 80 字") String title,
            @NotBlank(message = "说说内容不能为空") @Size(max = 5000, message = "说说内容不能超过 5000 字") String content,
            @Size(max = 300, message = "摘要不能超过 300 字") String description,
            @Size(max = 40, message = "日期格式不正确") String date,
            @Size(max = 80, message = "地点不能超过 80 字") String location,
            @Size(max = 40, message = "心情不能超过 40 字") String mood,
            @Size(max = 40, message = "天气不能超过 40 字") String weather,
            @Size(max = 20, message = "标签最多 20 个") List<@Size(max = 30, message = "标签名过长") String> tags,
            @Size(max = 500, message = "图片地址过长") String image,
            @Size(max = 20, message = "视频最多 20 个") List<@Size(max = 500, message = "视频地址过长") String> video,
            @Size(max = 20, message = "视频封面最多 20 个") List<@Size(max = 500, message = "视频封面地址过长") String> videoPosters,
            @Size(max = 2_000_000, message = "正文过长") String body
    ) {
    }

    public record Moment(
            String id,
            String title,
            String content,
            String description,
            String date,
            String updated,
            String location,
            String mood,
            String weather,
            List<String> tags,
            String image,
            List<String> video,
            List<String> videoPosters,
            String body,
            String gitStatus,
            boolean needsPublish,
            Instant fileModifiedAt,
            String urlPath,
            String publicUrl
    ) {
    }

    public record DeleteResponse(boolean deleted, String id) {
    }

    public record MomentList(List<Moment> items, long total, int page, int size, List<String> tags, long all) {
    }

    public static List<String> cleanList(List<String> values) {
        if (values == null) {
            return new ArrayList<>();
        }
        List<String> result = new ArrayList<>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String trimmed = value.strip();
            if (!trimmed.isEmpty() && !result.contains(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }
}
