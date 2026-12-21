package com.example.blogplatform.images;

import java.time.Instant;
import java.util.List;

public final class ImageModels {

    private ImageModels() {
    }

    public record ImageItem(
            String path,
            String name,
            String url,
            String markdown,
            long sizeBytes,
            Integer width,
            Integer height,
            String type,
            Instant modifiedAt,
            String gitStatus,
            int references,
            List<String> referencedBy,
            boolean unused
    ) {
    }

    public record ImageStats(
            long total,
            long totalBytes,
            long referenced,
            long unused,
            long unusedBytes,
            long newCount
    ) {
    }

    public record ImageListResponse(
            List<ImageItem> items,
            long total,
            int page,
            int size,
            List<String> folders,
            ImageStats stats
    ) {
    }

    public record UploadResponse(
            ImageItem item,
            boolean duplicate,
            String originalName,
            boolean synced,
            String syncMessage,
            String commit
    ) {
        public UploadResponse(ImageItem item, boolean duplicate, String originalName) {
            this(item, duplicate, originalName, false, "未启用图床同步", null);
        }
    }

    public record DeleteResponse(
            boolean deleted,
            String path,
            boolean synced,
            String syncMessage,
            String commit
    ) {
        public DeleteResponse(boolean deleted, String path) {
            this(deleted, path, false, "未启用图床同步", null);
        }
    }

    public record RenameRequest(String name) {
    }

    public record RenameResponse(
            ImageItem item,
            String oldPath,
            boolean renamed,
            int updatedReferences,
            List<String> updatedFiles,
            boolean synced,
            String syncMessage,
            String commit
    ) {
    }

    public record ImageReferenceDetails(int references, List<String> referencedBy) {
    }
}
