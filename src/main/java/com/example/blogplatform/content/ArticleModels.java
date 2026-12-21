package com.example.blogplatform.content;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Request and response shapes for the article API. See docs/API.md.
 */
public final class ArticleModels {

    private ArticleModels() {
    }

    public record Cover(
            @NotBlank(message = "封面标题不能为空") @Size(max = 80, message = "封面标题过长") String title,
            @NotBlank(message = "封面副标题不能为空") @Size(max = 160, message = "封面副标题过长") String subtitle,
            @NotBlank(message = "封面图标不能为空") @Size(max = 80, message = "封面图标过长") String icon,
            @Min(value = 0, message = "封面焦点需在 0-100 之间") @Max(value = 100, message = "封面焦点需在 0-100 之间") Integer focus
    ) {
    }

    public record ArticleRequest(
            @Size(max = 200, message = "路径过长") String id,
            @NotBlank(message = "标题不能为空") @Size(max = 120, message = "标题不能超过 120 字") String title,
            @Size(max = 300, message = "摘要不能超过 300 字") String description,
            String date,
            @Size(max = 500, message = "封面图地址过长") String image,
            @Pattern(regexp = "tech|story|", message = "文章类型只能是 tech 或 story") String type,
            @Size(max = 10, message = "分类最多 10 个") List<@Size(max = 30, message = "分类名过长") String> categories,
            @Size(max = 20, message = "标签最多 20 个") List<@Size(max = 30, message = "标签名过长") String> tags,
            @Min(value = 0, message = "推荐值需在 0-99 之间") @Max(value = 99, message = "推荐值需在 0-99 之间") Integer recommend,
            @Valid Cover cover,
            @Size(max = 2_000_000, message = "正文过长") String body
    ) {
    }

    public record ArticleSummary(
            String id,
            String slug,
            String title,
            String description,
            String date,
            String updated,
            String image,
            List<String> categories,
            List<String> tags,
            String type,
            int recommend,
            String status,
            String origin,
            int wordCount,
            int readingMinutes,
            Instant fileModifiedAt,
            String gitStatus,
            String urlPath,
            String publicUrl,
            boolean needsPublish
    ) {
    }

    public record ArticleDetail(
            String id,
            String slug,
            String title,
            String description,
            String date,
            String updated,
            String image,
            List<String> categories,
            List<String> tags,
            String type,
            int recommend,
            String status,
            String origin,
            int wordCount,
            int readingMinutes,
            Instant fileModifiedAt,
            String gitStatus,
            String urlPath,
            String publicUrl,
            boolean needsPublish,
            String body,
            Cover cover
    ) {
        public ArticleSummary toSummary() {
            return new ArticleSummary(id, slug, title, description, date, updated, image, categories, tags,
                    type, recommend, status, origin, wordCount, readingMinutes, fileModifiedAt, gitStatus,
                    urlPath, publicUrl, needsPublish);
        }
    }

    public record PreviewRequest(@Size(max = 2_000_000, message = "正文过长") String body) {
    }

    public record PreviewResponse(String html, int wordCount, int readingMinutes) {
    }

    public record TaxonomyItem(String name, long count) {
    }

    public record Taxonomy(List<TaxonomyItem> categories, List<TaxonomyItem> tags) {
    }

    public record DeleteResponse(boolean deleted, String id) {
    }

    public record DraftPublishResponse(ArticleDetail article) {
    }

    public record UnpublishResponse(ArticleDetail draft) {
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
