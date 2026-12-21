package com.example.blogplatform.imports;

import com.example.blogplatform.content.ArticleModels;

import java.time.Instant;
import java.util.List;

/**
 * Request / response shapes for the Markdown import center. See docs/API.md (导入文章).
 *
 * <p>Flow: {@code POST /api/imports/analyze} stages uploaded files under the platform data
 * directory and returns a read-only plan; {@code POST /api/imports/commit} applies the
 * reviewed items. Every field sent back by the client is re-validated on commit.</p>
 */
public final class ImportModels {

    private ImportModels() {
    }

    public static final String TARGET_DRAFT = "draft";
    public static final String TARGET_LIBRARY = "library";

    public static final String CONFLICT_RENAME = "rename";
    public static final String CONFLICT_SKIP = "skip";
    public static final String CONFLICT_OVERWRITE = "overwrite";

    /** User-tunable options shared by analyze and commit. All fields are nullable on input. */
    public record ImportOptions(
            String target,
            String conflict,
            Boolean downloadRemoteImages,
            Boolean inferMetadata,
            Boolean extractDescription,
            Boolean stripTitleHeading,
            String folderPrefix
    ) {
        public static ImportOptions defaults() {
            return new ImportOptions(TARGET_DRAFT, CONFLICT_RENAME, false, true, true, true, "");
        }
    }

    /** One image reference discovered in a candidate. */
    public record ImportImage(
            String original,
            String kind,
            String fileName,
            String status,
            String url,
            String message
    ) {
    }

    /** A parsed candidate shown in the review step. */
    public record ImportItem(
            String sourceId,
            String fileName,
            String relativePath,
            String format,
            String title,
            String description,
            String date,
            String id,
            String target,
            String conflict,
            String conflictState,
            String existingId,
            String existingTitle,
            String existingStatus,
            String duplicateOf,
            String duplicateTitle,
            String duplicateReason,
            boolean included,
            boolean sourceDraft,
            String type,
            List<String> categories,
            List<String> tags,
            int recommend,
            String image,
            ArticleModels.Cover cover,
            int wordCount,
            int readingMinutes,
            int bodyChars,
            List<String> warnings,
            List<String> errors,
            List<String> metadataSources,
            List<ImportImage> images,
            String body,
            String previewBody
    ) {
    }

    public record ImportSummary(
            int total,
            int included,
            int ready,
            int conflicts,
            int duplicates,
            int errors,
            int images,
            int warnings
    ) {
    }

    public record ImportPlan(
            String batchId,
            Instant createdAt,
            ImportOptions options,
            List<ImportItem> items,
            ImportSummary summary,
            List<String> warnings
    ) {
    }

    /** Editable fields for one item. Null means "keep the analyzed value". */
    public record ImportItemDecision(
            String sourceId,
            Boolean included,
            String title,
            String description,
            String date,
            String id,
            String target,
            String conflict,
            String type,
            List<String> categories,
            List<String> tags,
            Integer recommend,
            String image
    ) {
    }

    public record ImportCommitRequest(
            String batchId,
            List<ImportItemDecision> items,
            ImportOptions options
    ) {
    }

    public record ImportOutcome(
            String sourceId,
            String fileName,
            String title,
            String id,
            String target,
            String status,
            String message,
            String editUrl,
            String urlPath,
            String publicUrl,
            List<String> warnings,
            List<ImportImage> images
    ) {
    }

    public record ImportResult(
            String batchId,
            String actor,
            Instant finishedAt,
            ImportOptions options,
            List<ImportOutcome> outcomes,
            int total,
            int imported,
            int created,
            int renamed,
            int overwritten,
            int skipped,
            int failed,
            int imagesUploaded,
            List<String> warnings
    ) {
    }

    public record ImportHistoryResponse(List<ImportResult> items) {
    }

    public record DiscardRequest(String batchId) {
    }

    public record DiscardResponse(boolean discarded, String batchId) {
    }
}
