package com.example.blogplatform.images;

import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.common.TimeUtils;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class ImageService {

    private static final Logger log = LoggerFactory.getLogger(ImageService.class);

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("jpg", "jpeg", "png", "gif", "webp", "avif");
    /** Existing assets may include SVG/ICO; they are listed and previewable but new SVG uploads are refused. */
    private static final Set<String> LISTABLE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "webp", "avif", "svg", "ico");
    private static final Pattern FOLDER_SEGMENT = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,60}$");
    private static final Pattern SAFE_NAME_CHAR = Pattern.compile("[^\\p{L}\\p{N}._-]");
    private static final long MAX_DIMENSION_PROBE_BYTES = 64L * 1024 * 1024;

    private final WorkspaceService workspace;
    private final GitService git;
    private final ImageGitSyncService gitSync;
    private final ImageReferenceIndex references;
    private final PlatformProperties properties;

    private record Dimension(Integer width, Integer height) {
    }

    private record CachedDimension(long modified, long size, Dimension dimension) {
    }

    private final Map<String, CachedDimension> dimensionCache = new ConcurrentHashMap<>();

    public ImageService(WorkspaceService workspace, GitService git, ImageGitSyncService gitSync,
                        ImageReferenceIndex references, PlatformProperties properties) {
        this.workspace = workspace;
        this.git = git;
        this.gitSync = gitSync;
        this.references = references;
        this.properties = properties;
    }

    /** Single-image upload limit shared by the upload dialog, API and import center. */
    public long maxFileSizeBytes() {
        return properties.getUpload().getMaxFileSizeBytes();
    }

    // ------------------------------------------------------------------ listing

    /** Local snapshot of the image library, scanned once without touching the network. */
    public record ImageScan(List<ImageModels.ImageItem> items, ImageModels.ImageStats stats, List<String> paths) {
    }

    public ImageModels.ImageListResponse list(String q, String filter, String sort, int page, int size) {
        try {
            gitSync.pullIfNeeded();
        } catch (RuntimeException e) {
            log.warn("拉取图床更新失败，继续使用本地图片列表：{}", e.getMessage());
        }
        ImageScan scan = scanLocal(true);
        List<ImageModels.ImageItem> all = scan.items();
        String keyword = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        String mode = filter == null || filter.isBlank() ? "all" : filter.toLowerCase(Locale.ROOT);
        List<ImageModels.ImageItem> filtered = all.stream()
                .filter(i -> keyword.isEmpty() || i.path().toLowerCase(Locale.ROOT).contains(keyword))
                .filter(i -> switch (mode) {
                    case "unused" -> i.unused();
                    case "referenced" -> i.references() > 0;
                    case "new" -> "??".equals(i.gitStatus());
                    default -> true;
                })
                .sorted(imageComparator(sort))
                .toList();
        int safeSize = Math.max(1, Math.min(size, 200));
        int safePage = Math.max(1, page);
        int from = Math.min((safePage - 1) * safeSize, filtered.size());
        int to = Math.min(from + safeSize, filtered.size());
        return new ImageModels.ImageListResponse(
                filtered.subList(from, to), filtered.size(), safePage, safeSize, folders(all), scan.stats());
    }

    private Comparator<ImageModels.ImageItem> imageComparator(String sort) {
        String value = sort == null ? "modified_desc" : sort;
        return switch (value) {
            case "name_asc" -> Comparator.comparing(ImageModels.ImageItem::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(ImageModels.ImageItem::path);
            case "size_desc" -> Comparator.comparingLong(ImageModels.ImageItem::sizeBytes).reversed()
                    .thenComparing(ImageModels.ImageItem::path);
            default -> Comparator.comparing(ImageModels.ImageItem::modifiedAt,
                    Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(ImageModels.ImageItem::path);
        };
    }

    /**
     * Scans all images without remote synchronization. Read-only callers such as the overview
     * and health check use this so they never block on a network {@code git fetch}, and can
     * skip image dimension probing when only counts/paths are needed.
     */
    public ImageScan scanLocal(boolean includeDimensions) {
        List<String> paths = imagePaths();
        List<ImageModels.ImageItem> items = scanAll(paths, includeDimensions);
        return new ImageScan(items, stats(items), paths);
    }

    private List<ImageModels.ImageItem> scanAll() {
        return scanAll(imagePaths(), true);
    }

    private List<ImageModels.ImageItem> scanAll(List<String> paths, boolean includeDimensions) {
        ImageReferenceIndex.Index index = references.build(paths);
        boolean nestedRepo = gitSync.isEnabled();
        Map<String, String> nestedStatuses = nestedRepo ? gitSync.statusByPath() : Map.of();
        Map<String, GitService.GitChange> outerChanges = nestedRepo ? Map.of() : git.statusByPath();
        List<ImageModels.ImageItem> items = new ArrayList<>();
        for (String path : paths) {
            Path file = workspace.imagesDir().resolve(path).normalize();
            if (!file.startsWith(workspace.imagesDir()) || !Files.isRegularFile(file)) {
                continue;
            }
            try {
                long size = Files.size(file);
                Set<String> refFiles = index.forImage(path);
                String status;
                if (nestedRepo) {
                    status = nestedStatuses.get(path);
                } else {
                    status = outerChanges.containsKey("images/" + path)
                            ? outerChanges.get("images/" + path).status() : null;
                }
                Dimension d = includeDimensions ? dimension(file) : new Dimension(null, null);
                String url = workspace.publicUrlForImage(path);
                String name = file.getFileName().toString();
                items.add(new ImageModels.ImageItem(
                        path, name, url,
                        "![" + name.replace("]", "\\]") + "](" + url + ")",
                        size, d.width(), d.height(), extension(name),
                        Files.getLastModifiedTime(file).toInstant(),
                        status, refFiles.size(), new ArrayList<>(refFiles), refFiles.isEmpty()
                ));
            } catch (IOException e) {
                log.warn("Cannot read image {}: {}", path, e.getMessage());
            }
        }
        return items;
    }

    private List<String> imagePaths() {
        List<String> paths = new ArrayList<>();
        if (!Files.isDirectory(workspace.imagesDir())) {
            return paths;
        }
        try (Stream<Path> stream = Files.walk(workspace.imagesDir())) {
            stream.filter(Files::isRegularFile)
                    .map(p -> workspace.imagesDir().relativize(p).toString().replace('\\', '/'))
                    .filter(ImageService::isAllowedExtensionPath)
                    .filter(p -> !p.startsWith("."))
                    .sorted()
                    .forEach(paths::add);
        } catch (IOException e) {
            throw ApiException.internal("读取图床目录失败：" + e.getMessage());
        }
        return paths;
    }

    private static boolean isAllowedExtensionPath(String path) {
        return LISTABLE_EXTENSIONS.contains(extension(path));
    }

    private List<String> folders(List<ImageModels.ImageItem> images) {
        Set<String> folders = new LinkedHashSet<>();
        folders.add("");
        for (ImageModels.ImageItem item : images) {
            int slash = item.path().lastIndexOf('/');
            if (slash > 0) {
                folders.add(item.path().substring(0, slash));
            }
        }
        return new ArrayList<>(folders);
    }

    private ImageModels.ImageStats stats(List<ImageModels.ImageItem> all) {
        long totalBytes = 0;
        long unused = 0;
        long unusedBytes = 0;
        long referenced = 0;
        long newCount = 0;
        for (ImageModels.ImageItem i : all) {
            totalBytes += i.sizeBytes();
            if (i.unused()) {
                unused++;
                unusedBytes += i.sizeBytes();
            } else {
                referenced++;
            }
            if ("??".equals(i.gitStatus())) {
                newCount++;
            }
        }
        return new ImageModels.ImageStats(all.size(), totalBytes, referenced, unused, unusedBytes, newCount);
    }

    public ImageModels.ImageItem getByPath(String path) {
        String normalized = normalizeImagePath(path);
        for (ImageModels.ImageItem item : scanAll()) {
            if (item.path().equals(normalized)) {
                return item;
            }
        }
        throw ApiException.notFound("IMAGE_NOT_FOUND", "图片不存在：" + path);
    }

    /** Lightweight stats used by dashboard and health checks (no remote pull or dimension probes). */
    public ImageModels.ImageStats stats() {
        return scanLocal(false).stats();
    }

    /** All valid image paths relative to images/, used for reference validation. */
    public List<String> allImagePaths() {
        return imagePaths();
    }

    // ------------------------------------------------------------------ upload

    public synchronized ImageModels.UploadResponse upload(MultipartFile file, String folder) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("EMPTY_FILE", "请选择要上传的图片文件");
        }
        long max = properties.getUpload().getMaxFileSizeBytes();
        if (file.getSize() > max) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE",
                    "图片不能超过 " + (max / 1024 / 1024) + " MB", null);
        }
        String originalName = file.getOriginalFilename() == null ? "image" : file.getOriginalFilename();
        String ext = extension(originalName);
        if (!ALLOWED_EXTENSIONS.contains(ext)) {
            throw ApiException.badRequest("UNSUPPORTED_IMAGE_TYPE", "仅支持 JPG、PNG、GIF、WebP、AVIF 图片");
        }
        String normalizedFolder = normalizeFolder(folder);
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw ApiException.badRequest("EMPTY_FILE", "读取上传文件失败");
        }
        if (bytes.length == 0) {
            throw ApiException.badRequest("EMPTY_FILE", "上传文件为空");
        }
        if (bytes.length > max) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", "图片文件过大", null);
        }
        String detected = detectType(bytes);
        if (detected == null || !matchesExtension(ext, detected)) {
            throw ApiException.badRequest("UNSUPPORTED_IMAGE_TYPE", "文件内容与图片格式不符，请上传真实图片");
        }
        String hash = sha256(bytes).substring(0, 12);
        String baseName = sanitizeBaseName(originalName, ext);
        String candidateName = baseName + "." + ext;
        Path folderPath = normalizedFolder.isEmpty()
                ? workspace.imagesDir()
                : workspace.imagesDir().resolve(normalizedFolder).normalize();
        if (!folderPath.startsWith(workspace.imagesDir())) {
            throw ApiException.badRequest("INVALID_FOLDER", "图床目录不合法");
        }
        try {
            Files.createDirectories(folderPath);
            // 1. Same name + same content: reuse the existing file.
            Path existing = folderPath.resolve(candidateName);
            if (Files.isRegularFile(existing) && hash.equals(sha256(Files.readAllBytes(existing)).substring(0, 12))) {
                return uploaded(existing, true, originalName);
            }
            // 2. Same name + different content: append a short content hash.
            if (Files.exists(existing)) {
                candidateName = baseName + "-" + hash + "." + ext;
                existing = folderPath.resolve(candidateName);
                if (Files.isRegularFile(existing)
                        && hash.equals(sha256(Files.readAllBytes(existing)).substring(0, 12))) {
                    return uploaded(existing, true, originalName);
                }
            }
            // 3. Another file with identical content under a different name: still copy as named for predictable URLs.
            Path temp = Files.createTempFile(folderPath, ".upload-", ".tmp");
            try {
                Files.write(temp, bytes);
                try {
                    Files.move(temp, existing, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(temp, existing, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
            String rel = relative(existing);
            dimensionCache.remove(rel);
            return uploaded(existing, false, originalName);
        } catch (IOException e) {
            throw ApiException.internal("保存图片失败：" + e.getMessage());
        }
    }

    private ImageModels.UploadResponse uploaded(Path file, boolean duplicate, String originalName) {
        String rel = relative(file);
        ImageModels.ImageItem item = getByPath(rel);
        ImageGitSyncService.SyncResult sync = gitSync.sync(rel,
                (duplicate ? "复用图床图片：" : "上传图床图片：") + rel);
        return new ImageModels.UploadResponse(item, duplicate, originalName,
                sync.synced(), sync.message(), sync.commit());
    }

    private String normalizeFolder(String folder) {
        if (folder == null || folder.isBlank()) {
            return "";
        }
        String value = folder.strip().replace('\\', '/');
        if (value.startsWith("/")) {
            throw ApiException.badRequest("INVALID_FOLDER", "图床目录必须是相对路径，不能以 / 开头");
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty()) {
            return "";
        }
        if (value.length() > 120) {
            throw ApiException.badRequest("INVALID_FOLDER", "图床目录过长");
        }
        for (String segment : value.split("/")) {
            if (!FOLDER_SEGMENT.matcher(segment).matches() || segment.equals(".") || segment.equals("..")) {
                throw ApiException.badRequest("INVALID_FOLDER",
                        "图床目录只能包含字母、数字、点、下划线和短横线，例如 covers/2026-12");
            }
        }
        return value;
    }

    private String sanitizeBaseName(String originalName, String ext) {
        String name = fileName(originalName);
        String lower = name.toLowerCase(Locale.ROOT);
        String suffix = "." + ext.toLowerCase(Locale.ROOT);
        if (lower.endsWith(suffix)) {
            name = name.substring(0, name.length() - suffix.length());
        }
        return sanitizeStem(name);
    }

    private String sanitizeStem(String originalName) {
        String name = originalName;
        name = SAFE_NAME_CHAR.matcher(name).replaceAll("-");
        name = name.replaceAll("-{2,}", "-").replaceAll("^[-_.]+|[-_.]+$", "");
        if (name.isBlank()) {
            name = "image";
        }
        if (name.length() > 80) {
            name = name.substring(0, 80);
        }
        if (name.startsWith(".")) {
            name = "image-" + name.substring(1);
        }
        return name;
    }

    private static String detectType(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "jpeg";
        }
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
            return "png";
        }
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a') {
            return "gif";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "webp";
        }
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            String brand = new String(b, 8, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (brand.equals("avif") || brand.equals("avis") || brand.equals("mif1")) {
                return "avif";
            }
        }
        return null;
    }

    private static boolean matchesExtension(String ext, String detected) {
        return switch (ext) {
            case "jpg", "jpeg" -> detected.equals("jpeg");
            default -> ext.equals(detected);
        };
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ delete / raw

    public synchronized ImageModels.RenameResponse rename(String path, String requestedName) {
        String oldPath = normalizeImagePath(path);
        String oldFileName = fileName(oldPath);
        String newFileName = normalizeRenamedFileName(oldFileName, requestedName);
        int slash = oldPath.lastIndexOf('/');
        String parent = slash < 0 ? "" : oldPath.substring(0, slash);
        String newPath = parent.isEmpty() ? newFileName : parent + "/" + newFileName;

        if (oldPath.equals(newPath)) {
            return new ImageModels.RenameResponse(
                    getByPath(oldPath), oldPath, false, 0, List.of(),
                    false, "图片名称未变化", null);
        }

        Path oldFile = workspace.resolveInside(workspace.imagesDir(), oldPath);
        Path newFile = workspace.resolveInside(workspace.imagesDir(), newPath);
        boolean caseOnly = oldPath.equalsIgnoreCase(newPath);
        if (Files.exists(newFile)) {
            boolean sameFile = false;
            try {
                sameFile = Files.isSameFile(oldFile, newFile);
            } catch (IOException ignored) {
                // Treat an unreadable target as a conflict.
            }
            if (!(caseOnly && sameFile)) {
                throw ApiException.conflict("IMAGE_NAME_CONFLICT",
                        "已存在同名图片：" + newPath);
            }
        }

        ImageReferenceIndex.RenamePlan plan = references.planRename(oldPath, newPath);
        List<ImageReferenceIndex.Replacement> applied = new ArrayList<>();
        try {
            for (ImageReferenceIndex.Replacement replacement : plan.replacements()) {
                writeTextAtomically(replacement.file(), replacement.updatedContent());
                applied.add(replacement);
            }
            moveImageFile(oldFile, newFile, caseOnly);
        } catch (IOException | RuntimeException e) {
            rollbackReferences(applied);
            throw ApiException.internal("重命名图片失败：" + e.getMessage());
        } finally {
            references.invalidate();
        }

        dimensionCache.remove(oldPath);
        dimensionCache.remove(newPath);
        ImageModels.ImageItem item = getByPath(newPath);
        ImageGitSyncService.SyncResult sync = gitSync.syncRename(oldPath, newPath,
                "重命名图床图片：" + oldPath + " → " + newPath);
        if (sync.synced()) {
            try {
                item = getByPath(newPath);
            } catch (RuntimeException e) {
                log.warn("读取重命名后的图片状态失败：{}", e.getMessage());
            }
        }
        return new ImageModels.RenameResponse(
                item,
                oldPath,
                true,
                plan.updatedReferences(),
                new ArrayList<>(plan.files()),
                sync.synced(),
                sync.message(),
                sync.commit()
        );
    }

    private String normalizeRenamedFileName(String oldFileName, String requestedName) {
        if (requestedName == null || requestedName.isBlank()) {
            throw ApiException.badRequest("INVALID_IMAGE_NAME", "图片名称不能为空");
        }
        String value = requestedName.strip();
        if (value.indexOf('\0') >= 0 || value.contains("/") || value.contains("\\")) {
            throw ApiException.badRequest("INVALID_IMAGE_NAME", "只能修改图片名称，不能包含目录分隔符");
        }

        int oldDot = oldFileName.lastIndexOf('.');
        String oldExt = oldDot < 0 ? "" : oldFileName.substring(oldDot + 1);
        String oldExtLower = oldExt.toLowerCase(Locale.ROOT);
        String baseInput = value;
        int dot = value.lastIndexOf('.');
        if (dot >= 0) {
            String suffix = value.substring(dot + 1);
            if (suffix.equalsIgnoreCase(oldExtLower)) {
                baseInput = value.substring(0, dot);
            } else if (LISTABLE_EXTENSIONS.contains(suffix.toLowerCase(Locale.ROOT))) {
                throw ApiException.badRequest("IMAGE_EXTENSION_CHANGE",
                        "暂不支持修改图片扩展名，请保留 ." + oldExt);
            }
        }
        String sanitized = sanitizeStem(baseInput);
        return oldExt.isEmpty() ? sanitized : sanitized + "." + oldExt;
    }

    private void moveImageFile(Path source, Path target, boolean caseOnly) throws IOException {
        if (caseOnly) {
            Path temp = Files.createTempFile(source.getParent(), ".image-rename-", ".tmp");
            Files.deleteIfExists(temp);
            moveAtomicallyOrFallback(source, temp);
            try {
                moveAtomicallyOrFallback(temp, target);
            } catch (IOException e) {
                try {
                    Files.move(temp, source, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
            return;
        }
        moveAtomicallyOrFallback(source, target);
    }

    private static void moveAtomicallyOrFallback(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        }
    }

    private static void writeTextAtomically(Path target, String content) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".rename-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void rollbackReferences(List<ImageReferenceIndex.Replacement> applied) {
        for (int i = applied.size() - 1; i >= 0; i--) {
            ImageReferenceIndex.Replacement replacement = applied.get(i);
            try {
                writeTextAtomically(replacement.file(), replacement.originalContent());
            } catch (IOException | RuntimeException e) {
                log.error("回滚图片引用失败 {}：{}", replacement.file(), e.getMessage());
            }
        }
    }

    public synchronized ImageModels.DeleteResponse delete(String path, boolean force) {
        String normalized = normalizeImagePath(path);
        Path file = workspace.resolveInside(workspace.imagesDir(), normalized);
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("IMAGE_NOT_FOUND", "图片不存在：" + path);
        }
        List<String> refs = new ArrayList<>(references.build(List.of(normalized)).forImage(normalized));
        if (!refs.isEmpty() && !force) {
            throw ApiException.conflict("IMAGE_IN_USE",
                    "这张图片仍被 " + refs.size() + " 个文件引用，请先移除引用或确认强制删除",
                    new ImageModels.ImageReferenceDetails(refs.size(), refs));
        }
        try {
            Path backup = workspace.dataDir().resolve("trash").resolve("images")
                    .resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").format(LocalDateTime.now(TimeUtils.ZONE)))
                    .resolve(normalized);
            Files.createDirectories(backup.getParent());
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            Files.delete(file);
            dimensionCache.remove(normalized);
            ImageGitSyncService.SyncResult sync = gitSync.sync(normalized, "删除图床图片：" + normalized);
            return new ImageModels.DeleteResponse(true, normalized,
                    sync.synced(), sync.message(), sync.commit());
        } catch (IOException e) {
            throw ApiException.internal("删除图片失败：" + e.getMessage());
        }
    }

    public Path rawFile(String path) {
        String normalized = normalizeImagePath(path);
        Path file = workspace.resolveInside(workspace.imagesDir(), normalized);
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("IMAGE_NOT_FOUND", "图片不存在：" + path);
        }
        return file;
    }

    public static String contentType(Path file) {
        String ext = extension(file.getFileName().toString());
        return switch (ext) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "avif" -> "image/avif";
            case "svg" -> "image/svg+xml";
            default -> "application/octet-stream";
        };
    }

    // ------------------------------------------------------------------ helpers

    private String normalizeImagePath(String path) {
        if (path == null || path.isBlank()) {
            throw ApiException.badRequest("INVALID_PATH", "图片路径不能为空");
        }
        String value = path.replace('\\', '/').strip();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        if (value.startsWith("images/")) {
            value = value.substring(7);
        }
        try {
            Path resolved = workspace.resolveInside(workspace.imagesDir(), value);
            if (!Files.isRegularFile(resolved)) {
                throw ApiException.notFound("IMAGE_NOT_FOUND", "图片不存在：" + path);
            }
            return workspace.imagesDir().relativize(resolved).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_PATH", "图片路径不合法");
        }
    }

    private Dimension dimension(Path file) {
        try {
            long modified = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            String key = workspace.imagesDir().relativize(file).toString();
            CachedDimension cached = dimensionCache.get(key);
            if (cached != null && cached.modified() == modified && cached.size() == size) {
                return cached.dimension();
            }
            Dimension d = probeDimension(file);
            dimensionCache.put(key, new CachedDimension(modified, size, d));
            return d;
        } catch (Exception e) {
            return new Dimension(null, null);
        }
    }

    private static Dimension probeDimension(Path file) {
        if (extension(file.getFileName().toString()).equals("avif")) {
            return new Dimension(null, null);
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(file.toFile())) {
            if (input == null) {
                return new Dimension(null, null);
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                return new Dimension(null, null);
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                return new Dimension(reader.getWidth(0), reader.getHeight(0));
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            return new Dimension(null, null);
        }
    }

    private String relative(Path file) {
        return workspace.imagesDir().relativize(file).toString().replace('\\', '/');
    }

    private static String fileName(String path) {
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash < 0 ? normalized : normalized.substring(slash + 1);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
