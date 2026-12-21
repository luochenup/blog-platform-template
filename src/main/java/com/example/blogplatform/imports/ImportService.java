package com.example.blogplatform.imports;

import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.common.TimeUtils;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.content.ArticleModels;
import com.example.blogplatform.content.ArticleService;
import com.example.blogplatform.content.FrontmatterService;
import com.example.blogplatform.content.MarkdownService;
import com.example.blogplatform.images.ImageModels;
import com.example.blogplatform.images.ImageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The import center's backend: stage uploads, analyze them into a reviewable plan, then
 * apply the reviewed decisions. Nothing touches the blog workspace during analysis.
 */
@Service
public class ImportService {

    private static final Logger log = LoggerFactory.getLogger(ImportService.class);

    private static final Pattern BATCH_ID = Pattern.compile("^imp-\\d{8}-[0-9a-f]{6}$");
    private static final Pattern SAFE_ID = Pattern.compile("^[^/\\\\\\x00-\\x1F]+(?:/[^/\\\\\\x00-\\x1F]+)*$");
    private static final Pattern SAFE_SEGMENT_FORBIDDEN = Pattern.compile("[<>:\"|?*#%\\x00-\\x1F]");
    private static final Set<String> MARKDOWN_EXT = Set.of("md", "markdown", "mdown", "mkd", "mdx");
    private static final Set<String> HTML_EXT = Set.of("html", "htm");
    private static final Set<String> TEXT_EXT = Set.of("txt");
    private static final Set<String> IMAGE_EXT = Set.of("jpg", "jpeg", "png", "gif", "webp", "avif", "svg", "ico", "bmp");
    private static final Set<String> IGNORED_NAMES = Set.of(".ds_store", "thumbs.db", "desktop.ini");
    // `references` is a legal blog field but is not edited by the platform; leave it out so it is
    // carried through as an unknown front matter field and preserved on import/overwrite.
    private static final Set<String> KNOWN_KEYS = Set.of("title", "description", "date", "updated", "image", "cover",
            "type", "categories", "tags", "recommend", "draft", "readingTime");

    private static final long MAX_ZIP_ENTRIES = 400;
    private static final long MAX_ZIP_ENTRY_BYTES = 60L * 1024 * 1024;
    private static final long MAX_ZIP_TOTAL_BYTES = 120L * 1024 * 1024;
    private static final Duration STAGING_TTL = Duration.ofHours(12);
    private static final DateTimeFormatter DATE_TIME = TimeUtils.FRONTMATTER_DATE;
    private static final DateTimeFormatter BATCH_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private final WorkspaceService workspace;
    private final FrontmatterService frontmatter;
    private final ImportParser parser;
    private final ArticleService articles;
    private final ImageService images;
    private final MarkdownService markdown;
    private final AuditService audit;
    private final ObjectMapper mapper;

    private final SecureRandom random = new SecureRandom();
    // Redirects are followed manually (see downloadRemote) so every hop is re-validated and a
    // public URL cannot bounce the server to an internal/metadata address.
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public ImportService(WorkspaceService workspace, FrontmatterService frontmatter, ImportParser parser,
                         ArticleService articles, ImageService images, MarkdownService markdown,
                         AuditService audit, ObjectMapper mapper) {
        this.workspace = workspace;
        this.frontmatter = frontmatter;
        this.parser = parser;
        this.articles = articles;
        this.images = images;
        this.markdown = markdown;
        this.audit = audit;
        this.mapper = mapper;
    }

    // ------------------------------------------------------------------ storage

    private Path importsDir() {
        return workspace.contentDataDir().resolve("imports");
    }

    private Path stagingRoot() {
        return importsDir().resolve("staging");
    }

    private Path historyDir() {
        return importsDir().resolve("history");
    }

    private Path committedMarker(String batchId) {
        return importsDir().resolve("committed").resolve(batchId + ".marker");
    }

    private Path batchDir(String batchId) {
        if (batchId == null || !BATCH_ID.matcher(batchId).matches()) {
            throw ApiException.badRequest("IMPORT_BAD_REQUEST", "批次编号不合法");
        }
        Path dir = stagingRoot().resolve(batchId).normalize();
        if (!dir.startsWith(stagingRoot())) {
            throw ApiException.badRequest("IMPORT_BAD_REQUEST", "批次编号不合法");
        }
        return dir;
    }

    private void purgeExpired() {
        Path root = stagingRoot();
        if (!Files.isDirectory(root)) {
            return;
        }
        Instant cutoff = Instant.now().minus(STAGING_TTL);
        try (Stream<Path> stream = Files.list(root)) {
            stream.filter(Files::isDirectory).forEach(dir -> {
                try {
                    Instant modified = Files.getLastModifiedTime(dir).toInstant();
                    if (modified.isBefore(cutoff)) {
                        deleteTree(dir);
                    }
                } catch (IOException ignored) {
                    // best-effort housekeeping only
                }
            });
        } catch (IOException e) {
            log.warn("Cannot clean import staging directory: {}", e.getMessage());
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ internal manifest shapes

    private record StoredImage(String original, String kind, String fileName, String assetKey, String status,
                               String url, String message) {
        ImportModels.ImportImage toView() {
            return new ImportModels.ImportImage(original, kind, fileName, status, url, message);
        }
    }

    private record StoredItem(String sourceId, String fileName, String relativePath, String format,
                              Map<String, Object> metadata, String body, String previewBody, String id, String target,
                              boolean sourceDraft, String conflict, String conflictState, String existingId,
                              String existingTitle, String existingStatus, String duplicateOf, String duplicateTitle,
                              String duplicateReason, boolean included, List<String> warnings, List<String> errors,
                              List<String> metadataSources, List<StoredImage> images) {
    }

    private record BatchManifest(String batchId, Instant createdAt, ImportModels.ImportOptions options,
                                 List<StoredItem> items, List<String> warnings) {
    }

    // ------------------------------------------------------------------ options

    private ImportModels.ImportOptions parseOptions(String raw, ImportModels.ImportOptions base) {
        ImportModels.ImportOptions fallback = base == null ? ImportModels.ImportOptions.defaults() : base;
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            JsonNode node = mapper.readTree(raw);
            if (node == null || node.isNull()) {
                return fallback;
            }
            if (!node.isObject()) {
                throw ApiException.badRequest("IMPORT_BAD_OPTIONS", "导入选项格式不正确");
            }
            String target = textOr(node, "target", fallback.target());
            String conflict = textOr(node, "conflict", fallback.conflict());
            Boolean download = boolOr(node, "downloadRemoteImages", fallback.downloadRemoteImages());
            Boolean infer = boolOr(node, "inferMetadata", fallback.inferMetadata());
            Boolean extract = boolOr(node, "extractDescription", fallback.extractDescription());
            Boolean strip = boolOr(node, "stripTitleHeading", fallback.stripTitleHeading());
            String prefix = textOr(node, "folderPrefix", fallback.folderPrefix());
            return normalizeOptions(new ImportModels.ImportOptions(target, conflict, download, infer, extract, strip, prefix));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("IMPORT_BAD_OPTIONS", "导入选项无法解析：" + e.getMessage());
        }
    }

    private static String textOr(JsonNode node, String field, String fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        return value.asText();
    }

    private static Boolean boolOr(JsonNode node, String field, Boolean fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        String text = value.asText().strip().toLowerCase(Locale.ROOT);
        if (text.equals("true") || text.equals("1") || text.equals("yes")) {
            return true;
        }
        if (text.equals("false") || text.equals("0") || text.equals("no")) {
            return false;
        }
        return fallback;
    }

    private ImportModels.ImportOptions normalizeOptions(ImportModels.ImportOptions raw) {
        ImportModels.ImportOptions d = ImportModels.ImportOptions.defaults();
        String target = raw.target() == null ? d.target() : raw.target().strip().toLowerCase(Locale.ROOT);
        if (!target.equals(ImportModels.TARGET_DRAFT) && !target.equals(ImportModels.TARGET_LIBRARY)) {
            throw ApiException.badRequest("IMPORT_BAD_OPTIONS", "导入目标只能是 draft 或 library");
        }
        String conflict = raw.conflict() == null ? d.conflict() : raw.conflict().strip().toLowerCase(Locale.ROOT);
        if (!List.of(ImportModels.CONFLICT_RENAME, ImportModels.CONFLICT_SKIP, ImportModels.CONFLICT_OVERWRITE).contains(conflict)) {
            throw ApiException.badRequest("IMPORT_BAD_OPTIONS", "冲突策略只能是 rename、skip 或 overwrite");
        }
        String prefix = raw.folderPrefix() == null ? "" : raw.folderPrefix().strip().replace('\\', '/');
        while (prefix.startsWith("/")) {
            prefix = prefix.substring(1);
        }
        while (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        if (prefix.length() > 120) {
            throw ApiException.badRequest("IMPORT_BAD_OPTIONS", "统一 ID 前缀过长（最多 120 字符）");
        }
        if (!prefix.isEmpty()) {
            for (String seg : prefix.split("/")) {
                if (seg.isBlank() || seg.equals(".") || seg.equals("..") || seg.startsWith(".")
                        || SAFE_SEGMENT_FORBIDDEN.matcher(seg).find()) {
                    throw ApiException.badRequest("IMPORT_BAD_OPTIONS", "统一 ID 前缀包含不合法的路径段：" + seg);
                }
            }
        }
        return new ImportModels.ImportOptions(target, conflict,
                Boolean.TRUE.equals(raw.downloadRemoteImages()), Boolean.TRUE.equals(raw.inferMetadata()),
                Boolean.TRUE.equals(raw.extractDescription()), Boolean.TRUE.equals(raw.stripTitleHeading()), prefix);
    }

    // ------------------------------------------------------------------ analyze

    public ImportModels.ImportPlan analyze(List<MultipartFile> files, String text, String optionsJson) {
        purgeExpired();
        ImportModels.ImportOptions options = parseOptions(optionsJson, null);
        List<MultipartFile> uploads = files == null ? List.of() : files.stream().filter(Objects::nonNull).toList();

        String batchId = "imp-" + BATCH_DATE.format(LocalDateTime.now(TimeUtils.ZONE)) + "-" + randomHex(6);
        Path dir = batchDir(batchId);
        Path assetsDir = dir.resolve("assets");
        Path manifestFile = dir.resolve("manifest.json");

        List<Candidate> candidates = new ArrayList<>();
        Map<String, Path> assets = new LinkedHashMap<>();
        List<String> batchWarnings = new ArrayList<>();
        Set<String> ignoredNames = new LinkedHashSet<>();
        Set<String> usedAssetKeys = new HashSet<>();
        long[] zipBudget = {MAX_ZIP_TOTAL_BYTES};

        try {
            Files.createDirectories(assetsDir);
            int imageCounter = 0;
            for (MultipartFile upload : uploads) {
                if (upload == null || upload.isEmpty()) {
                    continue;
                }
                String original = safeUploadName(upload.getOriginalFilename());
                if (original.isEmpty()) {
                    continue;
                }
                String ext = extension(original);
                if (ext.equals("zip")) {
                    try {
                        readZip(upload.getBytes(), assetsDir, candidates, assets, usedAssetKeys, batchWarnings, ignoredNames, zipBudget);
                    } catch (IOException | IllegalArgumentException e) {
                        batchWarnings.add("压缩包 " + original + " 解析失败：" + e.getMessage());
                    }
                } else if (isCandidateExt(ext)) {
                    candidates.add(new Candidate(original, original, upload.getBytes(), Instant.now(), false));
                } else if (IMAGE_EXT.contains(ext)) {
                    byte[] bytes = upload.getBytes();
                    String key = uniqueAssetKey(original, usedAssetKeys);
                    Path target = assetsDir.resolve(key).normalize();
                    if (!target.startsWith(assetsDir)) {
                        batchWarnings.add("已忽略路径不安全的图片：" + original);
                        continue;
                    }
                    Files.createDirectories(target.getParent());
                    Files.write(target, bytes);
                    assets.put(key, target);
                    imageCounter++;
                } else {
                    ignoredNames.add(original);
                }
            }
            if (text != null && !text.isBlank()) {
                candidates.add(new Candidate("粘贴内容.md", "粘贴内容.md", text.getBytes(StandardCharsets.UTF_8),
                        Instant.now(), true));
            }
            if (candidates.isEmpty()) {
                deleteTree(dir);
                throw ApiException.badRequest("IMPORT_EMPTY", "没有可导入的内容：请选择 Markdown / HTML / TXT / ZIP 文件，或粘贴 Markdown 文本");
            }
            if (!ignoredNames.isEmpty()) {
                batchWarnings.add("已忽略 " + ignoredNames.size() + " 个不支持的文件：" + String.join("、", limited(ignoredNames, 5)));
            }
            if (candidates.size() > 200) {
                batchWarnings.add("本批次共 " + candidates.size() + " 个文件，仅解析前 200 个；其余请分批导入");
                candidates = new ArrayList<>(candidates.subList(0, 200));
            }

            Map<String, String> existingByTitle = new HashMap<>();
            Map<String, String> existingByBody = new HashMap<>();
            loadExistingIndex(existingByTitle, existingByBody);

            Set<String> seenIds = new HashSet<>();
            Set<String> seenTitles = new HashSet<>();
            Map<String, String> seenBody = new HashMap<>();
            List<StoredItem> items = new ArrayList<>();
            int idx = 0;
            for (Candidate candidate : candidates) {
                idx++;
                String sourceId = "s" + idx;
                List<String> warnings = new ArrayList<>();
                List<String> errors = new ArrayList<>();
                List<String> sources = new ArrayList<>();
                String rawText = parser.decodeText(candidate.bytes, warnings);
                ImportParser.ParsedDocument doc = parser.parse(candidate.fileName, rawText, candidate.lastModified, options);
                warnings.addAll(doc.warnings());
                sources.addAll(doc.sources());
                Map<String, Object> metadata = new LinkedHashMap<>(doc.metadata());
                String body = doc.body() == null ? "" : doc.body();
                if (rawText == null || rawText.strip().isEmpty()) {
                    errors.add("文件内容为空，无法导入");
                }
                if (body.length() > 2_000_000) {
                    errors.add("正文过长（超过 2,000,000 字符），请拆分文件后再导入");
                }

                String title = str(metadata.get("title")).strip();
                if (title.isEmpty()) {
                    title = "未命名文章";
                }
                if (title.length() > 120) {
                    errors.add("标题超过 120 字，请缩短后再导入");
                }
                String description = str(metadata.get("description")).strip();
                if (description.length() > 300) {
                    description = description.substring(0, 300);
                    metadata.put("description", description);
                    warnings.add("摘要超过 300 字，已截断为 300 字；可在检查步骤中修改");
                }
                String date = normalizeDate(str(metadata.get("date")));
                if (!str(metadata.get("date")).isBlank() && date.isEmpty()) {
                    errors.add("无法识别文章日期：" + str(metadata.get("date")) + "（建议格式 yyyy-MM-dd HH:mm:ss）");
                }
                boolean sourceDraft = doc.draftFlag() || Boolean.TRUE.equals(metadata.get("draft"));
                String target = options.target();
                if (sourceDraft && ImportModels.TARGET_LIBRARY.equals(target)) {
                    target = ImportModels.TARGET_DRAFT;
                    warnings.add("源文件标记为草稿（draft: true），只能进入草稿箱；已改为导入草稿箱");
                } else if (sourceDraft) {
                    warnings.add("源文件标记为草稿（draft: true），将保存到草稿箱，不计入待上线文章");
                }

                String id = sanitizeSuggestedId(parser.suggestId(doc, candidate.relativePath, options), title);
                if (id.isEmpty() || !isValidId(id)) {
                    errors.add("无法生成合法的文章路径，请手动填写 ID");
                }

                // ---- image references ----
                // The front matter image is an article image too. Put it first so a local
                // cover is transferred before images encountered in the body, while the
                // LinkedHashSet keeps a cover reused in the body from being uploaded twice.
                LinkedHashSet<String> orderedRefs = new LinkedHashSet<>();
                String coverRef = str(metadata.get("image")).strip();
                if (!coverRef.isEmpty()) {
                    orderedRefs.add(coverRef);
                }
                orderedRefs.addAll(parser.findImageRefs(body));
                List<String> refs = new ArrayList<>(orderedRefs);
                Map<String, StoredImage> imageByRef = new LinkedHashMap<>();
                int n = 0;
                for (String ref : refs) {
                    n++;
                    StoredImage image = classifyImage(ref, n, candidate, assets, usedAssetKeys, batchId, options);
                    imageByRef.put(ref, image);
                }
                String previewBody = body;
                if (!imageByRef.isEmpty()) {
                    previewBody = parser.rewriteImageRefs(body, ref -> {
                        StoredImage image = imageByRef.get(ref);
                        if (image == null) {
                            return null;
                        }
                        if ("local".equals(image.kind) && image.assetKey != null) {
                            return stagingAssetUrl(batchId, image.assetKey);
                        }
                        return null; // remote / data / missing keep the original reference
                    });
                }
                for (StoredImage image : imageByRef.values()) {
                    if ("missing".equals(image.status)) {
                        warnings.add(image.message);
                    } else if ("data".equals(image.kind)) {
                        warnings.add("图片 " + image.fileName + " 以内嵌 Base64 保存，将在导入时转存图床");
                    } else if ("remote".equals(image.kind) && "pending".equals(image.status)) {
                        warnings.add("外链图片 " + image.fileName + " 将在导入时下载并转存图床（失败会保留原链接）");
                    }
                }

                // ---- conflict / duplicate detection ----
                String conflictState = "none";
                String existingId = null;
                String existingTitle = null;
                String existingStatus = null;
                boolean existsOnDisk = existsId(id);
                if (existsOnDisk) {
                    conflictState = "exists";
                    existingId = id;
                    existingTitle = existingTitle(id);
                    existingStatus = Files.isRegularFile(workspace.postsDir().resolve(id + ".md")) ? "PUBLISHED" : "DRAFT";
                } else if (seenIds.contains(id)) {
                    conflictState = "batch_duplicate";
                    existingId = id;
                    existingTitle = "本批次中较早的同名条目";
                    existingStatus = null;
                }
                String duplicateOf = null;
                String duplicateTitle = null;
                String duplicateReason = null;
                String titleKey = title.strip().toLowerCase(Locale.ROOT);
                String bodyHash = bodyHash(body);
                if (existingByTitle.containsKey(titleKey)) {
                    duplicateOf = existingByTitle.get(titleKey);
                    duplicateTitle = existingTitle(duplicateOf);
                    duplicateReason = "标题与已有文章相同";
                } else if (!bodyHash.isEmpty() && existingByBody.containsKey(bodyHash)) {
                    duplicateOf = existingByBody.get(bodyHash);
                    duplicateTitle = existingTitle(duplicateOf);
                    duplicateReason = "正文内容与已有文章相同";
                } else if (seenTitles.contains(titleKey)) {
                    duplicateOf = "batch";
                    duplicateTitle = title;
                    duplicateReason = "与本批次中另一篇文章标题相同";
                } else if (!bodyHash.isEmpty() && seenBody.containsKey(bodyHash)) {
                    duplicateOf = "batch";
                    duplicateTitle = seenBody.get(bodyHash);
                    duplicateReason = "与本批次中另一篇文章正文相同";
                }
                if (duplicateReason != null) {
                    warnings.add("疑似重复：" + duplicateReason + "（" + (duplicateTitle == null ? "已有内容" : duplicateTitle) + "）");
                }

                String conflict = options.conflict();
                boolean included = errors.isEmpty();
                if (included && conflictState.equals("exists") && conflict.equals(ImportModels.CONFLICT_SKIP)) {
                    included = false;
                    warnings.add("已存在同路径内容，按「跳过」策略默认不导入");
                } else if (included && conflictState.equals("batch_duplicate") && conflict.equals(ImportModels.CONFLICT_SKIP)) {
                    included = false;
                    warnings.add("与本批次前面的条目路径相同，按「跳过」策略默认不导入");
                }

                int wordCount = markdown.wordCount(body);
                int readingMinutes = markdown.readingMinutes(wordCount);
                ArticleModels.Cover cover = coverOf(metadata.get("cover"));
                String image = str(metadata.get("image"));
                List<String> categories = stringList(metadata.get("categories"));
                List<String> tags = stringList(metadata.get("tags"));
                String type = "story".equals(str(metadata.get("type"))) ? "story" : "tech";
                int recommend = intValue(metadata.get("recommend"), 0);

                items.add(new StoredItem(sourceId, candidate.fileName, candidate.relativePath, doc.format(), metadata,
                        body, previewBody, id, target, sourceDraft, conflict, conflictState, existingId, existingTitle,
                        existingStatus, duplicateOf, duplicateTitle, duplicateReason, included, warnings, errors,
                        sources, new ArrayList<>(imageByRef.values())));
                if (isValidId(id)) {
                    seenIds.add(id);
                }
                seenTitles.add(titleKey);
                if (!bodyHash.isEmpty()) {
                    seenBody.put(bodyHash, title);
                }
            }

            BatchManifest manifest = new BatchManifest(batchId, Instant.now(), options, items, batchWarnings);
            mapper.writerWithDefaultPrettyPrinter().writeValue(manifestFile.toFile(), manifest);

            List<ImportModels.ImportItem> views = items.stream().map(this::toView).toList();
            return new ImportModels.ImportPlan(batchId, manifest.createdAt(), options, views, summarize(items, batchWarnings), batchWarnings);
        } catch (ApiException e) {
            if (!Files.exists(manifestFile)) {
                deleteTree(dir);
            }
            throw e;
        } catch (IOException e) {
            deleteTree(dir);
            throw ApiException.internal("创建导入批次失败：" + e.getMessage());
        }
    }

    private record Candidate(String fileName, String relativePath, byte[] bytes, Instant lastModified, boolean pasted) {
    }

    private ImportModels.ImportItem toView(StoredItem item) {
        Map<String, Object> m = item.metadata();
        return new ImportModels.ImportItem(
                item.sourceId(), item.fileName(), item.relativePath(), item.format(),
                str(m.get("title")), str(m.get("description")), str(m.get("date")), item.id(), item.target(),
                item.conflict(), item.conflictState(), item.existingId(), item.existingTitle(), item.existingStatus(),
                item.duplicateOf(), item.duplicateTitle(), item.duplicateReason(), item.included(), item.sourceDraft(),
                "story".equals(str(m.get("type"))) ? "story" : "tech",
                stringList(m.get("categories")), stringList(m.get("tags")), intValue(m.get("recommend"), 0),
                str(m.get("image")), coverOf(m.get("cover")),
                markdown.wordCount(item.body()), markdown.readingMinutes(markdown.wordCount(item.body())),
                item.body().length(), item.warnings(), item.errors(), item.metadataSources(),
                item.images().stream().map(StoredImage::toView).toList(), item.body(), item.previewBody());
    }

    private ImportModels.ImportSummary summarize(List<StoredItem> items, List<String> batchWarnings) {
        int included = 0, ready = 0, conflicts = 0, duplicates = 0, errors = 0, imageCount = 0, warnings = batchWarnings == null ? 0 : batchWarnings.size();
        for (StoredItem item : items) {
            if (item.included()) {
                included++;
            }
            if (item.included() && item.errors().isEmpty()) {
                ready++;
            }
            if (!"none".equals(item.conflictState())) {
                conflicts++;
            }
            if (item.duplicateReason() != null) {
                duplicates++;
            }
            if (!item.errors().isEmpty()) {
                errors++;
            }
            imageCount += item.images().size();
            warnings += item.warnings().size();
        }
        return new ImportModels.ImportSummary(items.size(), included, ready, conflicts, duplicates, errors, imageCount, warnings);
    }

    // ------------------------------------------------------------------ analyze helpers

    private static boolean isCandidateExt(String ext) {
        return MARKDOWN_EXT.contains(ext) || HTML_EXT.contains(ext) || TEXT_EXT.contains(ext);
    }

    private static String safeUploadName(String name) {
        if (name == null) {
            return "";
        }
        String value = name.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        if (slash >= 0) {
            value = value.substring(slash + 1);
        }
        value = value.replaceAll("[\\x00-\\x1F]", "").strip();
        if (value.length() > 180) {
            String ext = extension(value);
            value = value.substring(0, 160) + (ext.isEmpty() ? "" : "." + ext);
        }
        return value;
    }

    private static String extension(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String baseName(String path) {
        String value = path.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        return slash >= 0 ? value.substring(slash + 1) : value;
    }

    private static String uniqueAssetKey(String key, Set<String> used) {
        if (used.add(key)) {
            return key;
        }
        String ext = extension(key);
        String stem = ext.isEmpty() ? key : key.substring(0, key.length() - ext.length() - 1);
        int n = 2;
        while (!used.add(stem + "-" + n + (ext.isEmpty() ? "" : "." + ext))) {
            n++;
        }
        return stem + "-" + n + (ext.isEmpty() ? "" : "." + ext);
    }

    private void readZip(byte[] bytes, Path targetAssetsDir, List<Candidate> candidates, Map<String, Path> assets,
                         Set<String> usedAssetKeys, List<String> batchWarnings, Set<String> ignoredNames, long[] budget)
            throws IOException {
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                entries++;
                if (entries > MAX_ZIP_ENTRIES) {
                    batchWarnings.add("ZIP 内文件超过 " + MAX_ZIP_ENTRIES + " 个，超出部分已忽略");
                    break;
                }
                String name = sanitizeZipPath(entry.getName());
                if (name.isEmpty() || isIgnoredZipPath(name)) {
                    continue;
                }
                byte[] content = readLimited(zip, MAX_ZIP_ENTRY_BYTES, budget);
                if (content == null) {
                    batchWarnings.add("ZIP 条目过大或超出总大小限制，已忽略：" + name);
                    break;
                }
                String ext = extension(name);
                if (isCandidateExt(ext)) {
                    String fileName = baseName(name);
                    candidates.add(new Candidate(fileName, name, content,
                            entry.getLastModifiedTime() != null ? entry.getLastModifiedTime().toInstant() : Instant.now(), false));
                } else if (IMAGE_EXT.contains(ext)) {
                    String key = uniqueAssetKey(name, usedAssetKeys);
                    Path target = targetAssetsDir.resolve(key).normalize();
                    if (!target.startsWith(targetAssetsDir)) {
                        batchWarnings.add("已忽略路径不安全的图片：" + name);
                        continue;
                    }
                    Files.createDirectories(target.getParent());
                    Files.write(target, content);
                    assets.put(key, target);
                } else if (!name.startsWith("__MACOSX/")) {
                    ignoredNames.add(name);
                }
            }
        } catch (IllegalArgumentException e) {
            batchWarnings.add("ZIP 解压失败：" + e.getMessage());
        }
    }

    private static String sanitizeZipPath(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.replace('\\', '/').replaceAll("[\\x00-\\x1F]", "");
        List<String> parts = new ArrayList<>();
        for (String part : value.split("/")) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                return ""; // zip-slip: drop the entry entirely
            }
            parts.add(part);
        }
        if (parts.isEmpty()) {
            return "";
        }
        return String.join("/", parts);
    }

    private static boolean isIgnoredZipPath(String name) {
        if (name.startsWith("__MACOSX/") || name.contains("/__MACOSX/")) {
            return true;
        }
        String base = baseName(name).toLowerCase(Locale.ROOT);
        if (IGNORED_NAMES.contains(base) || base.startsWith("._")) {
            return true;
        }
        // Skip hidden files and hidden directories (e.g. .git/, .obsidian/, .hidden.md).
        for (String segment : name.split("/")) {
            if (segment.startsWith(".")) {
                return true;
            }
        }
        return false;
    }

    /** Reads at most max bytes from the zip stream and charges the batch budget. Returns null when over limit. */
    private static byte[] readLimited(InputStream in, long max, long[] budget) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > max || total > budget[0]) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        budget[0] -= total;
        return out.toByteArray();
    }

    private static String randomHex(int length) {
        byte[] bytes = new byte[(length + 1) / 2];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes).substring(0, length);
    }

    private static List<String> limited(Set<String> values, int max) {
        List<String> list = new ArrayList<>(values);
        if (list.size() <= max) {
            return list;
        }
        List<String> result = new ArrayList<>(list.subList(0, max));
        result.add("等 " + values.size() + " 个");
        return result;
    }

    private StoredImage classifyImage(String ref, int index, Candidate candidate, Map<String, Path> assets,
                                      Set<String> usedAssetKeys, String batchId, ImportModels.ImportOptions options) {
        String value = ref == null ? "" : ref.strip();
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:image/")) {
            String mime = value.substring(5, Math.max(5, value.indexOf(';') > 0 ? value.indexOf(';') : value.indexOf(',')));
            String ext = switch (mime.toLowerCase(Locale.ROOT)) {
                case "image/png" -> "png";
                case "image/gif" -> "gif";
                case "image/webp" -> "webp";
                case "image/avif" -> "avif";
                default -> "jpg";
            };
            String name = "inline-" + index + "." + ext;
            return new StoredImage(value, "data", name, null, "pending", null,
                    "内嵌图片，将在导入时转存图床");
        }
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("//")) {
            String fileName = remoteFileName(value, index);
            if (Boolean.TRUE.equals(options.downloadRemoteImages())) {
                return new StoredImage(value, "remote", fileName, null, "pending", null,
                        "将在导入时下载并转存图床（失败会保留原链接）");
            }
            return new StoredImage(value, "remote", fileName, null, "kept", value, "保留外链，不下载");
        }
        // Local reference: resolve against the uploaded assets.
        String assetKey = resolveAssetKey(value, candidate.relativePath, assets);
        if (assetKey != null) {
            Path asset = assets.get(assetKey);
            String fileName = baseName(assetKey);
            String ext = extension(fileName);
            String message = IMAGE_EXT.contains(ext)
                    ? "已匹配到上传的本地图片，将在导入时转存图床"
                    : "不支持的图片格式，将保留原引用";
            return new StoredImage(value, "local", fileName, assetKey, "pending", null, message);
        }
        String fileName = baseName(value.split("[?#]")[0]);
        return new StoredImage(value, "missing", fileName, null, "missing", null,
                "未找到本地图片：" + value + "，已保留原引用");
    }

    private static String remoteFileName(String url, int index) {
        try {
            String path = URI.create(url.startsWith("//") ? "https:" + url : url).getPath();
            String name = path == null ? "" : baseName(path);
            name = URLDecoder.decode(name, StandardCharsets.UTF_8);
            name = name.replaceAll("[^\\p{L}\\p{N}._-]", "-");
            if (name.isBlank() || name.equals(".") || name.equals("..")) {
                name = "remote-" + index + ".jpg";
            }
            return name;
        } catch (Exception e) {
            return "remote-" + index + ".jpg";
        }
    }

    private String resolveAssetKey(String ref, String sourceRelativePath, Map<String, Path> assets) {
        if (assets.isEmpty()) {
            return null;
        }
        String value = ref.strip();
        if (value.startsWith("<") && value.endsWith(">")) {
            value = value.substring(1, value.length() - 1).strip();
        }
        try {
            value = URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
        int cut = value.indexOf('#');
        if (cut >= 0) {
            value = value.substring(0, cut);
        }
        cut = value.indexOf('?');
        if (cut >= 0) {
            value = value.substring(0, cut);
        }
        value = value.replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        if (value.isEmpty()) {
            return null;
        }
        // Build candidate paths, most specific first.
        LinkedHashSet<String> probes = new LinkedHashSet<>();
        String sourceDir = sourceRelativePath.contains("/")
                ? sourceRelativePath.substring(0, sourceRelativePath.lastIndexOf('/')) : "";
        if (!value.startsWith("../")) {
            probes.add(sourceDir.isEmpty() ? value : normalizeRelative(sourceDir + "/" + value));
        } else {
            probes.add(normalizeRelative(sourceDir + "/" + value));
        }
        probes.add(value);
        for (String prefix : List.of("images/", "static/images/", "public/images/", "assets/", "static/", "public/")) {
            if (value.startsWith(prefix)) {
                probes.add(value.substring(prefix.length()));
            }
        }
        probes.add("images/" + value);
        probes.add(baseName(value));
        for (String probe : probes) {
            if (probe == null || probe.isEmpty() || probe.startsWith("..")) {
                continue;
            }
            if (assets.containsKey(probe)) {
                return probe;
            }
        }
        // Case-insensitive and suffix fallback.
        String lowerValue = value.toLowerCase(Locale.ROOT);
        for (String key : assets.keySet()) {
            if (key.equalsIgnoreCase(value) || key.toLowerCase(Locale.ROOT).endsWith("/" + lowerValue)
                    || key.toLowerCase(Locale.ROOT).equals(lowerValue)) {
                return key;
            }
        }
        String base = baseName(value).toLowerCase(Locale.ROOT);
        for (String key : assets.keySet()) {
            if (baseName(key).toLowerCase(Locale.ROOT).equals(base)) {
                return key;
            }
        }
        return null;
    }

    /** Resolves "." and ".." segments in a relative path; returns null when it escapes the root. */
    private static String normalizeRelative(String path) {
        List<String> parts = new ArrayList<>();
        for (String part : path.replace('\\', '/').split("/")) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (parts.isEmpty()) {
                    return null;
                }
                parts.remove(parts.size() - 1);
            } else {
                parts.add(part);
            }
        }
        return String.join("/", parts);
    }

    private String stagingAssetUrl(String batchId, String assetKey) {
        StringBuilder encoded = new StringBuilder();
        for (String seg : assetKey.split("/")) {
            if (encoded.length() > 0) {
                encoded.append('/');
            }
            encoded.append(percentEncode(seg));
        }
        return "/api/imports/staging/" + batchId + "/asset/" + encoded;
    }

    private static String percentEncode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private void loadExistingIndex(Map<String, String> byTitle, Map<String, String> byBody) {
        try {
            List<ArticleModels.ArticleSummary> all = articles.list("all", null, null, "updated_desc");
            for (ArticleModels.ArticleSummary summary : all) {
                String key = summary.title() == null ? "" : summary.title().strip().toLowerCase(Locale.ROOT);
                if (!key.isEmpty()) {
                    byTitle.putIfAbsent(key, summary.id());
                }
            }
            for (ArticleModels.ArticleSummary summary : all) {
                try {
                    ArticleModels.ArticleDetail detail = "PUBLISHED".equals(summary.status())
                            ? articles.getPublished(summary.id()) : articles.getDraft(summary.id());
                    String hash = bodyHash(detail.body());
                    if (!hash.isEmpty()) {
                        byBody.putIfAbsent(hash, summary.id());
                    }
                } catch (Exception ignored) {
                    // One malformed article must not break duplicate detection.
                }
            }
        } catch (Exception e) {
            log.warn("Cannot build duplicate index: {}", e.getMessage());
        }
    }

    private static String bodyHash(String body) {
        if (body == null) {
            return "";
        }
        String normalized = body.replace("\r\n", "\n").strip();
        if (normalized.length() < 40) {
            return ""; // too short to be a meaningful duplicate signal
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "";
        }
    }

    private boolean existsId(String id) {
        return Files.isRegularFile(workspace.postsDir().resolve(id + ".md"))
                || Files.isRegularFile(workspace.draftsDir().resolve(id + ".md"));
    }

    private String existingTitle(String id) {
        for (Path dir : List.of(workspace.postsDir(), workspace.draftsDir())) {
            Path file = dir.resolve(id + ".md");
            if (Files.isRegularFile(file)) {
                try {
                    Map<String, Object> data = frontmatter.parse(Files.readString(file, StandardCharsets.UTF_8)).data();
                    String title = str(data.get("title"));
                    return title.isBlank() ? id : title;
                } catch (Exception e) {
                    return id;
                }
            }
        }
        return id;
    }

    // ------------------------------------------------------------------ commit

    /** Commit is serialized so the same batch cannot be applied twice concurrently. */
    public synchronized ImportModels.ImportResult commit(ImportModels.ImportCommitRequest request, String actor) {
        if (request == null || request.batchId() == null || request.batchId().isBlank()) {
            throw ApiException.badRequest("IMPORT_BAD_REQUEST", "缺少批次编号 batchId");
        }
        String batchId = request.batchId().strip();
        Path dir = batchDir(batchId);
        Path manifestFile = dir.resolve("manifest.json");
        if (!Files.isRegularFile(manifestFile)) {
            if (Files.isRegularFile(committedMarker(batchId))) {
                throw ApiException.conflict("IMPORT_ALREADY_COMMITTED", "该批次已经导入完成，请查看导入记录");
            }
            throw ApiException.notFound("IMPORT_BATCH_NOT_FOUND", "导入批次不存在或已过期（暂存有效期 12 小时），请重新上传分析");
        }
        BatchManifest manifest;
        try {
            manifest = mapper.readValue(manifestFile.toFile(), BatchManifest.class);
        } catch (IOException e) {
            throw ApiException.internal("读取导入批次失败：" + e.getMessage());
        }
        ImportModels.ImportOptions options = normalizeOptions(mergeOptions(manifest.options(), request.options()));
        Map<String, ImportModels.ImportItemDecision> decisions = new LinkedHashMap<>();
        if (request.items() != null) {
            for (ImportModels.ImportItemDecision d : request.items()) {
                if (d != null && d.sourceId() != null) {
                    decisions.put(d.sourceId(), d);
                }
            }
        }

        Path assetsDir = dir.resolve("assets");
        // id -> target ("draft" | "library") for items already written in this batch.
        Map<String, String> writtenTargets = new HashMap<>();
        List<ImportModels.ImportOutcome> outcomes = new ArrayList<>();
        List<String> batchWarnings = new ArrayList<>();
        int created = 0, renamed = 0, overwritten = 0, skipped = 0, failed = 0, imagesUploaded = 0;

        for (StoredItem item : manifest.items()) {
            ImportModels.ImportItemDecision decision = decisions.get(item.sourceId());
            // Omitted items / omitted `included` honor the analyzed default (false for
            // conflicts under the skip strategy and for items with blocking errors).
            boolean included = decision != null && decision.included() != null
                    ? Boolean.TRUE.equals(decision.included()) : item.included();
            if (!included) {
                skipped++;
                outcomes.add(outcome(item, "skipped", "未勾选，未导入", null, null, null, List.of(),
                        item.images().stream().map(StoredImage::toView).toList(), null, null));
                continue;
            }
            try {
                OutcomeDraft draft = commitOne(item, decision, options, assetsDir, writtenTargets);
                if ("skipped".equals(draft.status)) {
                    skipped++;
                } else if ("renamed".equals(draft.status)) {
                    renamed++;
                } else if ("overwritten".equals(draft.status)) {
                    overwritten++;
                } else {
                    created++;
                }
                imagesUploaded += draft.imagesUploaded;
                writtenTargets.put(draft.id, draft.outcome.target());
                outcomes.add(draft.outcome);
            } catch (ApiException e) {
                failed++;
                outcomes.add(outcome(item, "failed", e.getMessage(), decision == null ? null : decision.id(),
                        null, null, List.of(), item.images().stream().map(StoredImage::toView).toList(), null, null));
            } catch (Exception e) {
                log.error("Import item {} failed", item.sourceId(), e);
                failed++;
                outcomes.add(outcome(item, "failed", "导入失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()),
                        decision == null ? null : decision.id(), null, null, List.of(),
                        item.images().stream().map(StoredImage::toView).toList(), null, null));
            }
        }

        int imported = created + renamed + overwritten;
        Instant finishedAt = Instant.now();
        ImportModels.ImportResult result = new ImportModels.ImportResult(batchId, actor == null ? "system" : actor,
                finishedAt, options, outcomes, outcomes.size(), imported, created, renamed, overwritten, skipped, failed,
                imagesUploaded, batchWarnings);

        // Persist history, mark the batch as committed and drop staged files.
        try {
            Files.createDirectories(historyDir());
            String name = finishedAt.toEpochMilli() + "-" + batchId + ".json";
            mapper.writerWithDefaultPrettyPrinter().writeValue(historyDir().resolve(name).toFile(), result);
            Files.createDirectories(committedMarker(batchId).getParent());
            Files.writeString(committedMarker(batchId), finishedAt.toString(), StandardCharsets.UTF_8);
            pruneHistory();
        } catch (IOException e) {
            log.warn("Cannot persist import history for {}: {}", batchId, e.getMessage());
        }
        deleteTree(dir);
        audit.record(actor, "IMPORT_COMMIT", batchId,
                "导入文章 " + imported + " 篇（新增 " + created + "、改名 " + renamed + "、覆盖 " + overwritten
                        + "、跳过 " + skipped + "、失败 " + failed + "），转存图片 " + imagesUploaded + " 张");
        return result;
    }

    private record OutcomeDraft(String id, String status, ImportModels.ImportOutcome outcome, int imagesUploaded) {
    }

    private ImportModels.ImportOptions mergeOptions(ImportModels.ImportOptions base, ImportModels.ImportOptions override) {
        if (override == null) {
            return base;
        }
        return new ImportModels.ImportOptions(
                override.target() == null ? base.target() : override.target(),
                override.conflict() == null ? base.conflict() : override.conflict(),
                override.downloadRemoteImages() == null ? base.downloadRemoteImages() : override.downloadRemoteImages(),
                override.inferMetadata() == null ? base.inferMetadata() : override.inferMetadata(),
                override.extractDescription() == null ? base.extractDescription() : override.extractDescription(),
                override.stripTitleHeading() == null ? base.stripTitleHeading() : override.stripTitleHeading(),
                override.folderPrefix() == null ? base.folderPrefix() : override.folderPrefix());
    }

    private OutcomeDraft commitOne(StoredItem item, ImportModels.ImportItemDecision decision, ImportModels.ImportOptions options,
                                   Path assetsDir, Map<String, String> writtenTargets) throws IOException {
        Map<String, Object> metadata = item.metadata();
        List<String> warnings = new ArrayList<>();
        // ---- editable fields with validation ----
        String title = (decision != null && decision.title() != null
                ? decision.title() : str(metadata.get("title"))).strip();
        if (title.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_ERROR", "标题不能为空");
        }
        if (title.length() > 120) {
            throw ApiException.badRequest("VALIDATION_ERROR", "标题不能超过 120 字");
        }
        String description = decision != null && decision.description() != null
                ? decision.description().strip() : str(metadata.get("description")).strip();
        if (description.length() > 300) {
            throw ApiException.badRequest("VALIDATION_ERROR", "摘要不能超过 300 字");
        }
        String dateRaw = decision != null && decision.date() != null ? decision.date().strip() : str(metadata.get("date")).strip();
        String date;
        if (dateRaw.isEmpty()) {
            date = TimeUtils.nowFrontmatter();
        } else {
            date = normalizeDate(dateRaw);
            if (date.isEmpty()) {
                throw ApiException.badRequest("INVALID_DATE", "无法识别日期：" + dateRaw + "（建议格式 yyyy-MM-dd HH:mm:ss）");
            }
        }
        String rawId = decision != null && decision.id() != null ? decision.id().strip() : item.id();
        String id = normalizeRequestedId(rawId);
        if (id.isEmpty() || !isValidId(id)) {
            throw ApiException.badRequest("INVALID_ID", "文章路径不合法：不能为空、不能包含 ..、反斜杠或控制字符");
        }
        String target = decision != null && decision.target() != null ? decision.target().strip().toLowerCase(Locale.ROOT) : item.target();
        if (!target.equals(ImportModels.TARGET_DRAFT) && !target.equals(ImportModels.TARGET_LIBRARY)) {
            throw ApiException.badRequest("VALIDATION_ERROR", "导入目标只能是草稿箱或文章库");
        }
        if (item.sourceDraft()) {
            if (ImportModels.TARGET_LIBRARY.equals(target)) {
                // An explicit per-item request for the library is refused; a batch-level library
                // choice that the plan already downgraded to draft simply stays in the draft box.
                boolean explicitLibrary = decision != null && decision.target() != null
                        && ImportModels.TARGET_LIBRARY.equals(decision.target().strip().toLowerCase(Locale.ROOT));
                if (explicitLibrary) {
                    throw ApiException.badRequest("VALIDATION_ERROR",
                            "源文件标记为草稿（draft: true），只能导入草稿箱；如需进入文章库，请先导入草稿，再在草稿箱中「发布到文章库」");
                }
                target = ImportModels.TARGET_DRAFT;
                warnings.add("源文件标记为草稿（draft: true），只能进入草稿箱；如需上线，请导入后到草稿箱「发布到文章库」");
            } else {
                target = ImportModels.TARGET_DRAFT;
            }
        }
        String conflict = decision != null && decision.conflict() != null ? decision.conflict().strip().toLowerCase(Locale.ROOT)
                : (item.conflict() == null ? options.conflict() : item.conflict());
        if (!List.of(ImportModels.CONFLICT_RENAME, ImportModels.CONFLICT_SKIP, ImportModels.CONFLICT_OVERWRITE).contains(conflict)) {
            throw ApiException.badRequest("VALIDATION_ERROR", "冲突策略只能是自动重命名、跳过或覆盖");
        }
        String type = decision != null && decision.type() != null ? decision.type() : str(metadata.get("type"));
        type = "story".equals(type) ? "story" : "tech";
        List<String> categories = decision != null && decision.categories() != null
                ? cleanList(decision.categories(), 10, 30) : cleanList(stringList(metadata.get("categories")), 10, 30);
        List<String> tags = decision != null && decision.tags() != null
                ? cleanList(decision.tags(), 20, 30) : cleanList(stringList(metadata.get("tags")), 20, 30);
        int recommend;
        if (decision != null && decision.recommend() != null) {
            recommend = Math.max(0, Math.min(99, decision.recommend()));
        } else {
            recommend = Math.max(0, Math.min(99, intValue(metadata.get("recommend"), 0)));
        }
        String image = decision != null && decision.image() != null ? decision.image().strip() : str(metadata.get("image")).strip();
        ArticleModels.Cover cover = coverOf(metadata.get("cover"));
        if (cover != null && (cover.title().isBlank() || cover.subtitle().isBlank() || cover.icon().isBlank())) {
            cover = null;
            warnings.add("封面信息不完整，已忽略封面信息");
        }

        // ---- conflict resolution against current disk + earlier writes in this batch ----
        // Overwrite only replaces the file on the requested target side. If the same ID exists on
        // the other side (published post vs. local draft), we never delete it: the item is renamed
        // instead, so an overwrite can never silently remove content the user did not target.
        boolean postsExist = Files.isRegularFile(workspace.postsDir().resolve(id + ".md"));
        boolean draftExists = Files.isRegularFile(workspace.draftsDir().resolve(id + ".md"));
        String earlierTarget = writtenTargets.get(id);
        boolean targetOccupied = (target.equals(ImportModels.TARGET_LIBRARY) ? postsExist : draftExists)
                || target.equals(earlierTarget);
        boolean otherOccupied = (target.equals(ImportModels.TARGET_LIBRARY) ? draftExists : postsExist)
                || (earlierTarget != null && !target.equals(earlierTarget));
        boolean exists = targetOccupied || otherOccupied;
        boolean overwrite = false;
        String status = "imported";
        if (exists) {
            if (ImportModels.CONFLICT_SKIP.equals(conflict)) {
                return new OutcomeDraft(id, "skipped",
                        outcome(item, "skipped", "已存在同路径内容，按「跳过」策略未导入", id, target, null, warnings,
                                item.images().stream().map(StoredImage::toView).toList(), null, null), 0);
            }
            if (ImportModels.CONFLICT_OVERWRITE.equals(conflict) && targetOccupied && !otherOccupied) {
                overwrite = true;
                status = "overwritten";
            } else if (ImportModels.CONFLICT_OVERWRITE.equals(conflict)) {
                String renamedId = freeId(id, writtenTargets);
                warnings.add(otherOccupied && targetOccupied
                        ? "同 ID 在草稿箱与文章库两侧都存在，无法安全覆盖其中一侧，已自动改名为 " + renamedId
                        : "同 ID 的另一侧（" + (target.equals(ImportModels.TARGET_LIBRARY) ? "草稿箱" : "文章库")
                                + "）已有内容；为避免误删，已自动改名为 " + renamedId);
                id = renamedId;
                status = "renamed";
            } else {
                String renamedId = freeId(id, writtenTargets);
                warnings.add("路径 " + id + " 已存在，已自动改名为 " + renamedId);
                id = renamedId;
                status = "renamed";
            }
        }

        // ---- images: upload pending ones and rewrite references ----
        // Do not replace this with parallelStream / CompletableFuture.allOf. An article's
        // images are intentionally uploaded one by one: uploadStagedImage only returns after
        // the image has been saved and its image-host Git sync has completed (or failed).
        // The next image therefore cannot start before the previous one is completely done.
        SerialImageUploadResult imageUpload = uploadImagesSerially(item.images(), assetsDir, id, warnings);
        Map<String, String> uploadedByRef = imageUpload.uploadedByRef();
        Map<String, StoredImage> finalImages = imageUpload.finalImages();
        int uploadedCount = imageUpload.uploadedCount();
        String body = item.body();
        if (!uploadedByRef.isEmpty()) {
            body = parser.rewriteImageRefs(body, uploadedByRef::get);
        }
        if (body != null && body.length() > 2_000_000) {
            throw ApiException.badRequest("VALIDATION_ERROR", "正文过长（超过 2,000,000 字符），无法写入");
        }
        if (image.length() > 500) {
            throw ApiException.badRequest("VALIDATION_ERROR", "封面图地址不能超过 500 个字符");
        }
        if (!image.isEmpty() && uploadedByRef.containsKey(image)) {
            image = uploadedByRef.get(image);
        }
        if (cover != null) {
            // Cover title/subtitle may have been auto-derived from the original title; keep as analyzed.
            cover = new ArticleModels.Cover(cover.title(), cover.subtitle(), cover.icon(), cover.focus());
        }

        Map<String, Object> unknown = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            if (!KNOWN_KEYS.contains(entry.getKey()) && entry.getValue() != null) {
                unknown.put(entry.getKey(), entry.getValue());
            }
        }
        ArticleModels.ArticleRequest request = new ArticleModels.ArticleRequest(
                id, title, description, date, image, type, categories, tags, recommend, cover, body);
        ArticleModels.ArticleDetail saved = articles.importArticle(id, request, target, overwrite, unknown);

        String editUrl = (target.equals(ImportModels.TARGET_LIBRARY) ? "/admin/articles/edit?key=" : "/admin/drafts/edit?key=")
                + percentEncode(saved.id());
        String message;
        if ("renamed".equals(status)) {
            message = target.equals(ImportModels.TARGET_LIBRARY) ? "已写入文章库（路径冲突，已自动改名）" : "已保存到草稿箱（路径冲突，已自动改名）";
        } else if ("overwritten".equals(status)) {
            message = target.equals(ImportModels.TARGET_LIBRARY) ? "已覆盖写入文章库（旧文件已备份）" : "已覆盖草稿（旧文件已备份）";
        } else {
            message = target.equals(ImportModels.TARGET_LIBRARY) ? "已写入文章库，待发布中心正式发布" : "已保存到草稿箱";
        }
        if (uploadedCount > 0) {
            message += "，转存图片 " + uploadedCount + " 张";
        }
        ImportModels.ImportOutcome outcome = outcome(item, status, message, saved.id(), target, editUrl, warnings,
                finalImages.values().stream().map(StoredImage::toView).toList(),
                saved.urlPath(), saved.publicUrl());
        // Reflect any title edited in the review step, not the originally analyzed title.
        outcome = new ImportModels.ImportOutcome(outcome.sourceId(), outcome.fileName(), title, outcome.id(),
                outcome.target(), outcome.status(), outcome.message(), outcome.editUrl(), outcome.urlPath(),
                outcome.publicUrl(), outcome.warnings(), outcome.images());
        return new OutcomeDraft(saved.id(), status, outcome, uploadedCount);
    }

    private record Uploaded(String url, String path) {
    }

    private record SerialImageUploadResult(Map<String, String> uploadedByRef,
                                           Map<String, StoredImage> finalImages,
                                           int uploadedCount) {
    }

    /**
     * Transfers the images for one article in their first-appearance order.
     *
     * <p>This method is deliberately an ordinary blocking {@code for} loop. Besides making the
     * order deterministic, it prevents several image-host Git sync operations from racing with
     * each other and makes the next upload wait for the previous upload's complete response.</p>
     */
    private SerialImageUploadResult uploadImagesSerially(List<StoredImage> sourceImages,
                                                          Path assetsDir,
                                                          String articleId,
                                                          List<String> warnings) {
        Map<String, String> uploadedByRef = new LinkedHashMap<>();
        Map<String, StoredImage> finalImages = new LinkedHashMap<>();
        int uploadedCount = 0;
        int imageIndex = 0;
        for (StoredImage image0 : sourceImages == null ? List.<StoredImage>of() : sourceImages) {
            imageIndex++;
            StoredImage current = image0;
            if ("pending".equals(image0.status())) {
                try {
                    Uploaded uploaded = uploadStagedImage(image0, assetsDir, articleId, imageIndex);
                    if (uploaded != null) {
                        uploadedByRef.put(image0.original(), uploaded.url);
                        current = new StoredImage(image0.original(), image0.kind(), image0.fileName(), image0.assetKey(),
                                "uploaded", uploaded.url, "已转存图床：" + uploaded.url);
                        uploadedCount++;
                    } else {
                        current = new StoredImage(image0.original(), image0.kind(), image0.fileName(), image0.assetKey(),
                                "kept", image0.original(), image0.message() + "；格式不支持转存，已保留原引用");
                        warnings.add("图片 " + image0.fileName() + " 格式不支持转存，已保留原引用");
                    }
                } catch (Exception e) {
                    String reason = e.getMessage() == null || e.getMessage().isBlank() ? "未知错误" : e.getMessage();
                    current = new StoredImage(image0.original(), image0.kind(), image0.fileName(), image0.assetKey(),
                            "kept", image0.original(), "转存失败，已保留原引用：" + reason);
                    warnings.add("图片 " + image0.fileName() + " 转存失败，已保留原引用：" + reason);
                }
            }
            finalImages.put(image0.original(), current);
        }
        return new SerialImageUploadResult(uploadedByRef, finalImages, uploadedCount);
    }

    private Uploaded uploadStagedImage(StoredImage image, Path assetsDir, String articleId, int index) throws IOException {
        byte[] bytes;
        String fileName = image.fileName();
        if ("data".equals(image.kind())) {
            int comma = image.original().indexOf(',');
            if (comma < 0) {
                throw new IOException("内嵌图片数据格式不正确");
            }
            String meta = image.original().substring(5, comma);
            String payload = image.original().substring(comma + 1);
            bytes = meta.toLowerCase(Locale.ROOT).contains(";base64")
                    ? Base64.getMimeDecoder().decode(payload) : URLDecoder.decode(payload, StandardCharsets.UTF_8).getBytes(StandardCharsets.ISO_8859_1);
        } else if ("remote".equals(image.kind())) {
            bytes = downloadRemote(image.original());
        } else {
            if (image.assetKey() == null) {
                return null;
            }
            Path file = assetsDir.resolve(image.assetKey()).normalize();
            if (!file.startsWith(assetsDir) || !Files.isRegularFile(file)) {
                throw new IOException("暂存图片不存在：" + image.fileName());
            }
            bytes = Files.readAllBytes(file);
        }
        if (bytes.length == 0) {
            throw new IOException("图片内容为空");
        }
        long maxImageBytes = images.maxFileSizeBytes();
        if (bytes.length > maxImageBytes) {
            throw new IOException("图片超过 " + (maxImageBytes / 1024 / 1024) + " MB 上限");
        }
        String ext = extension(fileName);
        if (!Set.of("jpg", "jpeg", "png", "gif", "webp", "avif").contains(ext)) {
            return null;
        }
        String folder = "imports/" + LocalDate.now(TimeUtils.ZONE).format(DateTimeFormatter.ofPattern("yyyy-MM"));
        InMemoryMultipartFile multipart = new InMemoryMultipartFile(fileName, fileName, contentTypeFor(ext), bytes);
        ImageModels.UploadResponse response = images.upload(multipart, folder);
        return new Uploaded(response.item().url(), response.item().path());
    }

    private byte[] downloadRemote(String url) throws IOException {
        URI uri;
        try {
            uri = URI.create(url.startsWith("//") ? "https:" + url : url);
        } catch (Exception e) {
            throw new IOException("图片地址不合法");
        }
        // Follow up to 3 redirects manually; every hop goes through the same public-address check.
        for (int hop = 0; hop <= 3; hop++) {
            uri = validatePublicHttpUri(uri);
            HttpResponse<InputStream> response;
            try {
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(12))
                        .header("User-Agent", "BlogPlatform/1.0 (+image-import)")
                        .header("Accept", "image/*")
                        .GET().build();
                response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("下载被中断");
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("下载失败：" + e.getMessage());
            }
            int status = response.statusCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = response.headers().firstValue("Location").orElse("");
                try { response.body().close(); } catch (Exception ignored) { }
                if (location.isBlank()) {
                    throw new IOException("下载失败：重定向缺少目标地址");
                }
                if (hop == 3) {
                    throw new IOException("下载失败：重定向次数过多");
                }
                try {
                    uri = uri.resolve(location.strip());
                } catch (Exception e) {
                    throw new IOException("下载失败：重定向地址不合法");
                }
                continue;
            }
            if (status < 200 || status >= 300) {
                try { response.body().close(); } catch (Exception ignored) { }
                throw new IOException("下载失败：HTTP " + status);
            }
            try (InputStream in = response.body()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                long total = 0;
                int read;
                long maxRemoteBytes = images.maxFileSizeBytes();
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > maxRemoteBytes) {
                        throw new IOException("图片超过 " + (maxRemoteBytes / 1024 / 1024) + " MB 上限");
                    }
                    out.write(buffer, 0, read);
                }
                return out.toByteArray();
            }
        }
        throw new IOException("下载失败：重定向次数过多");
    }

    /** Validates scheme/host and refuses loopback, private, link-local, CGNAT, ULA and multicast targets. */
    private static URI validatePublicHttpUri(URI uri) throws IOException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IOException("只支持 http/https 图片地址");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IOException("图片地址缺少主机名");
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress() || address.isMulticastAddress()) {
                    throw new IOException("出于安全考虑，不下载内网地址的图片");
                }
                byte[] raw = address.getAddress();
                if (raw.length == 16) {
                    // IPv6 unique-local (fc00::/7) is not covered by isSiteLocalAddress on every JDK.
                    if ((raw[0] & 0xFE) == 0xFC) {
                        throw new IOException("出于安全考虑，不下载内网地址的图片");
                    }
                } else if (raw.length == 4) {
                    // IPv4 carrier-grade NAT 100.64.0.0/10.
                    int first = raw[0] & 0xFF;
                    int second = raw[1] & 0xFF;
                    if (first == 100 && second >= 64 && second <= 127) {
                        throw new IOException("出于安全考虑，不下载内网地址的图片");
                    }
                }
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("无法解析图片域名：" + host);
        }
        return uri;
    }

    private static String contentTypeFor(String ext) {
        return switch (ext) {
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "avif" -> "image/avif";
            default -> "image/jpeg";
        };
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b == null ? "" : b;
    }

    private String freeId(String id, Map<String, String> writtenTargets) {
        for (int suffix = 2; suffix < 10_000; suffix++) {
            String tail = "-" + suffix;
            // Keep the candidate within the 200-character id limit even for long user-edited ids.
            String base = id.length() + tail.length() > 200 ? id.substring(0, 200 - tail.length()) : id;
            String candidate = base + tail;
            if (!existsId(candidate) && !writtenTargets.containsKey(candidate) && isValidId(candidate)) {
                return candidate;
            }
        }
        // Extremely unlikely fallback: short random suffix rather than looping forever.
        String fallback = id.substring(0, Math.min(id.length(), 180)) + "-" + randomHex(8);
        return fallback;
    }

    private ImportModels.ImportOutcome outcome(StoredItem item, String status, String message, String id, String target,
                                               String editUrl, List<String> warnings, List<ImportModels.ImportImage> images,
                                               String urlPath, String publicUrl) {
        return new ImportModels.ImportOutcome(item.sourceId(), item.fileName(), str(item.metadata().get("title")),
                id, target, status, message, editUrl, urlPath, publicUrl, warnings == null ? List.of() : warnings,
                images == null ? List.of() : images);
    }

    // ------------------------------------------------------------------ history / discard / staging assets

    public ImportModels.ImportHistoryResponse history(int limit) {
        int safe = Math.max(1, Math.min(limit, 20));
        List<ImportModels.ImportResult> results = new ArrayList<>();
        if (Files.isDirectory(historyDir())) {
            try (Stream<Path> stream = Files.list(historyDir())) {
                List<Path> files = stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                        .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                        .limit(safe).toList();
                for (Path file : files) {
                    try {
                        results.add(mapper.readValue(file.toFile(), ImportModels.ImportResult.class));
                    } catch (Exception e) {
                        log.warn("Skipping unreadable import history {}: {}", file.getFileName(), e.getMessage());
                    }
                }
            } catch (IOException e) {
                log.warn("Cannot list import history: {}", e.getMessage());
            }
        }
        return new ImportModels.ImportHistoryResponse(results);
    }

    private void pruneHistory() {
        if (!Files.isDirectory(historyDir())) {
            return;
        }
        try (Stream<Path> stream = Files.list(historyDir())) {
            List<Path> files = stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()).toList();
            for (int i = 100; i < files.size(); i++) {
                try {
                    Files.deleteIfExists(files.get(i));
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }

    public ImportModels.DiscardResponse discard(String batchId) {
        if (batchId == null || !BATCH_ID.matcher(batchId.strip()).matches()) {
            throw ApiException.badRequest("IMPORT_BAD_REQUEST", "批次编号不合法");
        }
        deleteTree(batchDir(batchId.strip()));
        return new ImportModels.DiscardResponse(true, batchId.strip());
    }

    /** Returns the raw staged image bytes, or null when missing. */
    public Path stagingAsset(String batchId, String relativePath) {
        Path dir = batchDir(batchId);
        Path assets = dir.resolve("assets").normalize();
        if (relativePath == null || relativePath.isBlank()) {
            return null;
        }
        Path target = assets.resolve(relativePath.replace('\\', '/')).normalize();
        if (!target.startsWith(assets) || !Files.isRegularFile(target)) {
            return null;
        }
        return target;
    }

    // ------------------------------------------------------------------ small helpers

    private String sanitizeSuggestedId(String raw, String title) {
        String value = raw == null ? "" : raw.replace('\\', '/').strip();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.endsWith(".md")) {
            value = value.substring(0, value.length() - 3);
        }
        List<String> parts = new ArrayList<>();
        for (String part : value.split("/")) {
            String seg = part.strip();
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                continue;
            }
            seg = seg.replaceAll("[<>:\"|?*#%\\x00-\\x1F]", "-").replaceAll("-{2,}", "-");
            while (seg.startsWith(".") || seg.startsWith("~")) {
                seg = seg.substring(1);
            }
            while (seg.endsWith(".") || seg.endsWith(" ")) {
                seg = seg.substring(0, seg.length() - 1);
            }
            if (seg.isEmpty()) {
                continue;
            }
            if (seg.length() > 100) {
                seg = seg.substring(0, 100);
            }
            parts.add(seg);
        }
        String id = String.join("/", parts);
        if (id.length() > 200) {
            id = id.substring(0, 200);
        }
        if (id.isEmpty()) {
            String fallback = title == null || title.isBlank() ? "post" : title.strip();
            fallback = fallback.replaceAll("[<>:\"|?*#%\\\\/\\x00-\\x1F]", "-").replaceAll("\\s+", "-");
            fallback = fallback.replaceAll("-{2,}", "-").replaceAll("^-+|-+$", "");
            if (fallback.isEmpty()) {
                fallback = "post";
            }
            id = LocalDate.now(TimeUtils.ZONE).getYear() + "/" + fallback;
        }
        return id;
    }

    private String normalizeRequestedId(String raw) {
        String value = raw == null ? "" : raw.replace('\\', '/').strip();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        if (value.endsWith(".md")) {
            value = value.substring(0, value.length() - 3);
        }
        return value.strip();
    }

    private static boolean isValidId(String value) {
        if (value == null || value.isBlank() || value.length() > 200 || !SAFE_ID.matcher(value).matches()) {
            return false;
        }
        if (value.equals("test")) {
            return false;
        }
        for (String segment : value.split("/")) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..") || segment.startsWith(".")
                    || segment.startsWith("~") || segment.endsWith(".") || segment.endsWith(" ")
                    || segment.length() > 100) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String value = raw.strip();
        List<DateTimeFormatter> formats = List.of(
                DATE_TIME,
                DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
                DateTimeFormatter.ISO_LOCAL_DATE_TIME,
                DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm"),
                DateTimeFormatter.ofPattern("yyyy/MM/dd"),
                DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy.MM.dd"),
                DateTimeFormatter.ISO_LOCAL_DATE
        );
        for (DateTimeFormatter formatter : formats) {
            try {
                LocalDateTime parsed = formatter.equals(DateTimeFormatter.ISO_LOCAL_DATE)
                        ? LocalDate.parse(value, formatter).atStartOfDay()
                        : LocalDateTime.parse(value, formatter);
                return DATE_TIME.format(parsed);
            } catch (DateTimeParseException ignored) {
            }
        }
        try {
            return DATE_TIME.format(java.time.OffsetDateTime.parse(value).atZoneSameInstant(TimeUtils.ZONE).toLocalDateTime());
        } catch (DateTimeParseException ignored) {
        }
        try {
            return DATE_TIME.format(java.time.ZonedDateTime.parse(value).withZoneSameInstant(TimeUtils.ZONE).toLocalDateTime());
        } catch (DateTimeParseException ignored) {
        }
        try {
            return DATE_TIME.format(Instant.parse(value).atZone(TimeUtils.ZONE).toLocalDateTime());
        } catch (DateTimeParseException ignored) {
        }
        return "";
    }

    private static ArticleModels.Cover coverOf(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        String title = str(map.get("title")).strip();
        String subtitle = str(map.get("subtitle")).strip();
        String icon = str(map.get("icon")).strip();
        if (title.isEmpty() && subtitle.isEmpty() && icon.isEmpty()) {
            return null;
        }
        Integer focus = null;
        Object rawFocus = map.get("focus");
        if (rawFocus instanceof Number n) {
            focus = n.intValue();
        } else if (rawFocus != null && !str(rawFocus).isBlank()) {
            try {
                focus = Integer.parseInt(str(rawFocus).strip());
            } catch (NumberFormatException ignored) {
            }
        }
        if (focus == null) {
            focus = 50;
        }
        focus = Math.max(0, Math.min(100, focus));
        return new ArticleModels.Cover(title, subtitle, icon, focus);
    }

    private static List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item).strip());
                }
            }
            return result;
        }
        if (value instanceof String s && !s.isBlank()) {
            List<String> result = new ArrayList<>();
            for (String part : s.split("[,，、]")) {
                if (!part.isBlank()) {
                    result.add(part.strip());
                }
            }
            return result;
        }
        return new ArrayList<>();
    }

    private static List<String> cleanList(List<String> values, int max, int maxLen) {
        List<String> result = new ArrayList<>();
        if (values == null) {
            return result;
        }
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String trimmed = value.strip();
            if (trimmed.isEmpty() || trimmed.length() > maxLen || result.contains(trimmed)) {
                continue;
            }
            result.add(trimmed);
            if (result.size() >= max) {
                break;
            }
        }
        return result;
    }

    private static int intValue(Object value, int fallback) {
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value).strip());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** Minimal in-memory MultipartFile so ImageService can validate and store staged bytes. */
    private static final class InMemoryMultipartFile implements MultipartFile {
        private final String name;
        private final String originalName;
        private final String contentType;
        private final byte[] bytes;

        private InMemoryMultipartFile(String name, String originalName, String contentType, byte[] bytes) {
            this.name = name;
            this.originalName = originalName;
            this.contentType = contentType;
            this.bytes = bytes;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getOriginalFilename() {
            return originalName;
        }

        @Override
        public String getContentType() {
            return contentType;
        }

        @Override
        public boolean isEmpty() {
            return bytes == null || bytes.length == 0;
        }

        @Override
        public long getSize() {
            return bytes == null ? 0 : bytes.length;
        }

        @Override
        public byte[] getBytes() {
            return bytes == null ? new byte[0] : bytes.clone();
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(bytes == null ? new byte[0] : bytes);
        }

        @Override
        public void transferTo(File dest) throws IOException {
            Files.write(dest.toPath(), bytes);
        }

        @Override
        public void transferTo(Path dest) throws IOException {
            Files.write(dest, bytes);
        }
    }
}
