package com.example.blogplatform.content;

import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.common.TimeUtils;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class ArticleService {

    private static final Pattern SAFE_ID = Pattern.compile("^[^/\\\\\\x00-\\x1F]+(?:/[^/\\\\\\x00-\\x1F]+)*$");
    private static final DateTimeFormatter DATE_TIME = TimeUtils.FRONTMATTER_DATE;
    public static final String BROKEN_DESCRIPTION_PREFIX = "文章文件解析失败：";

    private final WorkspaceService workspace;
    private final FrontmatterService frontmatter;
    private final MarkdownService markdown;
    private final GitService git;
    private final SlugService slug;

    public ArticleService(WorkspaceService workspace, FrontmatterService frontmatter,
                          MarkdownService markdown, GitService git, SlugService slug) {
        this.workspace = workspace;
        this.frontmatter = frontmatter;
        this.markdown = markdown;
        this.git = git;
        this.slug = slug;
    }

    // ------------------------------------------------------------------ queries

    public List<ArticleModels.ArticleSummary> list(String status, String q, String category, String sort) {
        return list(status, q, category, sort, git.statusByPath());
    }

    /** Same as {@link #list} but reuses a working-tree status map already read for this request. */
    public List<ArticleModels.ArticleSummary> list(String status, String q, String category, String sort,
                                                   Map<String, GitService.GitChange> changes) {
        List<ArticleModels.ArticleSummary> all = details(status, changes).stream()
                .map(ArticleModels.ArticleDetail::toSummary)
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        String keyword = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        return all.stream()
                .filter(a -> keyword.isEmpty() || matches(a, keyword))
                .filter(a -> category == null || category.isBlank() || a.categories().contains(category.strip()))
                .sorted(comparator(sort))
                .toList();
    }

    /**
     * Returns full details (including body) for the requested status in one pass and one Git
     * status read. Used by health checks to avoid re-reading every file once per article.
     */
    public List<ArticleModels.ArticleDetail> details(String status, Map<String, GitService.GitChange> changes) {
        String normalizedStatus = status == null ? "all" : status.toLowerCase(Locale.ROOT);
        if (!List.of("all", "published", "draft").contains(normalizedStatus)) {
            throw ApiException.badRequest("INVALID_STATUS", "status 只能是 all、published 或 draft");
        }
        List<ArticleModels.ArticleDetail> all = new ArrayList<>();
        if (!"draft".equals(normalizedStatus)) {
            all.addAll(scanPublished(changes == null ? Map.of() : changes));
        }
        if (!"published".equals(normalizedStatus)) {
            all.addAll(scanDrafts());
        }
        return all;
    }

    private boolean matches(ArticleModels.ArticleSummary a, String keyword) {
        return contains(a.title(), keyword) || contains(a.description(), keyword)
                || contains(a.id(), keyword) || contains(a.type(), keyword)
                || a.tags().stream().anyMatch(t -> contains(t, keyword))
                || a.categories().stream().anyMatch(c -> contains(c, keyword));
    }

    private static boolean contains(String value, String keyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(keyword);
    }

    private Comparator<ArticleModels.ArticleSummary> comparator(String sort) {
        String value = sort == null ? "updated_desc" : sort;
        return switch (value) {
            case "date_desc" -> Comparator.comparing((ArticleModels.ArticleSummary a) -> nullToEmpty(a.date())).reversed();
            case "title_asc" -> Comparator.comparing(a -> nullToEmpty(a.title()));
            default -> Comparator.comparing((ArticleModels.ArticleSummary a) -> nullToEmpty(a.updated()))
                    .thenComparing(a -> nullToEmpty(a.date())).reversed();
        };
    }

    public ArticleModels.ArticleDetail getPublished(String id) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.postsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("ARTICLE_NOT_FOUND", "文章不存在：" + id);
        }
        return read(file, normalized, "PUBLISHED", "repo", git.statusByPath());
    }

    public ArticleModels.ArticleDetail getDraft(String id) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.draftsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("DRAFT_NOT_FOUND", "草稿不存在：" + id);
        }
        return read(file, normalized, "DRAFT", "local", Map.of());
    }

    public ArticleModels.Taxonomy taxonomy() {
        return taxonomy(list("all", null, null, null));
    }

    /** Counts categories/tags from an already loaded article list without re-scanning the workspace. */
    public ArticleModels.Taxonomy taxonomy(List<ArticleModels.ArticleSummary> everything) {
        Map<String, Long> categories = new LinkedHashMap<>();
        Map<String, Long> tags = new LinkedHashMap<>();
        for (ArticleModels.ArticleSummary a : everything) {
            for (String c : a.categories()) {
                categories.merge(c, 1L, Long::sum);
            }
            for (String t : a.tags()) {
                tags.merge(t, 1L, Long::sum);
            }
        }
        return new ArticleModels.Taxonomy(sortedCounts(categories), sortedCounts(tags));
    }

    private static List<ArticleModels.TaxonomyItem> sortedCounts(Map<String, Long> counts) {
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(e -> new ArticleModels.TaxonomyItem(e.getKey(), e.getValue()))
                .toList();
    }

    // ------------------------------------------------------------------ writes

    public synchronized ArticleModels.ArticleDetail updatePublished(String id, ArticleModels.ArticleRequest request) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.postsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("ARTICLE_NOT_FOUND", "文章不存在：" + id);
        }
        FrontmatterService.Parsed existing = readParsed(file);
        String now = TimeUtils.nowFrontmatter();
        Map<String, Object> data = buildMetadata(existing.data(), request, now, false);
        String content = frontmatter.compose(data, request.body());
        writeAtomically(file, content);
        return getPublished(normalized);
    }

    public synchronized ArticleModels.ArticleDetail saveDraft(String id, ArticleModels.ArticleRequest request) {
        String normalized = normalizeIdForCreate(id, request.title());
        Path postsTarget = workspace.resolveInside(workspace.postsDir(), normalized + ".md");
        if (Files.exists(postsTarget)) {
            throw ApiException.conflict("ARTICLE_EXISTS", "已存在同路径的已发布文章，请更换路径：" + normalized);
        }
        Path draftFile = workspace.resolveInside(workspace.draftsDir(), normalized + ".md");
        FrontmatterService.Parsed existing = Files.isRegularFile(draftFile)
                ? readParsed(draftFile)
                : new FrontmatterService.Parsed(new LinkedHashMap<>(), "");
        String now = TimeUtils.nowFrontmatter();
        Map<String, Object> data = buildMetadata(existing.data(), request, now, true);
        String content = frontmatter.compose(data, request.body());
        writeAtomically(draftFile, content);
        return getDraft(normalized);
    }

    public synchronized ArticleModels.DeleteResponse deletePublished(String id) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.postsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("ARTICLE_NOT_FOUND", "文章不存在：" + id);
        }
        backupAndDelete(file, "content/posts/" + normalized + ".md");
        return new ArticleModels.DeleteResponse(true, normalized);
    }

    public synchronized ArticleModels.DeleteResponse deleteDraft(String id) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.draftsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("DRAFT_NOT_FOUND", "草稿不存在：" + id);
        }
        backupAndDelete(file, "drafts/" + normalized + ".md");
        return new ArticleModels.DeleteResponse(true, normalized);
    }

    /**
     * Writes an imported article into either the local draft box ({@code target=draft}) or the
     * published library ({@code target=library}). The import center handles path conflicts and
     * passes {@code overwrite=true} only after the user confirmed overwriting; existing files
     * are backed up under {@code data/trash/<timestamp>/imports/...} first.
     *
     * <p>Unlike {@link #saveDraft}, this accepts a {@code library} target without requiring a
     * separate publish step, and it preserves unknown front matter fields from both the source
     * document and (when overwriting) the previous file.</p>
     */
    public synchronized ArticleModels.ArticleDetail importArticle(String id, ArticleModels.ArticleRequest request,
                                                                    String target, boolean overwrite,
                                                                    Map<String, Object> extraMetadata) {
        String normalized = normalizeIdForCreate(id, request.title());
        if (isIgnoredTestPath(normalized)) {
            throw ApiException.badRequest("INVALID_ID", "路径 test 被 .gitignore 忽略，不能用于文章");
        }
        boolean toLibrary = "library".equals(target);
        Path postsFile = workspace.resolveInside(workspace.postsDir(), normalized + ".md");
        Path draftFile = workspace.resolveInside(workspace.draftsDir(), normalized + ".md");
        Path targetFile = toLibrary ? postsFile : draftFile;
        Map<String, Object> preservedUnknown = new LinkedHashMap<>();
        if (!overwrite) {
            if (Files.exists(postsFile) || Files.exists(draftFile)) {
                throw ApiException.conflict("ARTICLE_EXISTS", "已存在同路径文章或草稿：" + normalized);
            }
        } else {
            // Keep unknown front matter fields from whichever existing file is being replaced.
            Path existing = Files.isRegularFile(postsFile) ? postsFile : (Files.isRegularFile(draftFile) ? draftFile : null);
            if (existing != null) {
                try {
                    Map<String, Object> existingData = readParsed(existing).data();
                    for (Map.Entry<String, Object> entry : existingData.entrySet()) {
                        if (!KNOWN_METADATA_KEYS.contains(entry.getKey()) && entry.getValue() != null) {
                            preservedUnknown.put(entry.getKey(), entry.getValue());
                        }
                    }
                } catch (Exception ignored) {
                    // A malformed previous file must not block an explicit overwrite.
                }
            }
            // Only replace the file on the target side. The other side (a published post vs. a
            // local draft sharing the same ID) is left untouched so an overwrite never silently
            // removes content the user did not ask to replace.
            if (Files.isRegularFile(targetFile)) {
                String backupName = toLibrary
                        ? "imports/content/posts/" + normalized + ".md"
                        : "imports/drafts/" + normalized + ".md";
                backupAndDelete(targetFile, backupName);
            }
        }
        Map<String, Object> base = new LinkedHashMap<>(preservedUnknown);
        if (extraMetadata != null) {
            for (Map.Entry<String, Object> entry : extraMetadata.entrySet()) {
                if (entry.getValue() != null && !KNOWN_METADATA_KEYS.contains(entry.getKey())) {
                    base.put(entry.getKey(), entry.getValue());
                }
            }
        }
        String now = TimeUtils.nowFrontmatter();
        Map<String, Object> data = buildMetadata(base, request, now, !toLibrary);
        String content = frontmatter.compose(data, request.body());
        writeAtomically(targetFile, content);
        return toLibrary ? getPublished(normalized) : getDraft(normalized);
    }

    // `references` is intentionally NOT listed: it is a legal blog field but is not edited by
    // the platform, so it must travel through the unknown-field preservation path.
    private static final java.util.Set<String> KNOWN_METADATA_KEYS = java.util.Set.of(
            "title", "description", "date", "updated", "image", "cover", "type", "categories",
            "tags", "recommend", "draft", "readingTime");

    /** Moves a published post into the local draft box. Live site changes only after the next release. */
    public synchronized ArticleModels.UnpublishResponse unpublish(String id) {
        String normalized = normalizeExistingId(id);
        Path source = workspace.resolveInside(workspace.postsDir(), normalized + ".md");
        if (!Files.isRegularFile(source)) {
            throw ApiException.notFound("ARTICLE_NOT_FOUND", "文章不存在：" + id);
        }
        Path target = workspace.resolveInside(workspace.draftsDir(), normalized + ".md");
        if (Files.exists(target)) {
            throw ApiException.conflict("DRAFT_EXISTS", "草稿箱已存在同路径草稿，请先处理：" + normalized);
        }
        try {
            Files.createDirectories(target.getParent());
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw ApiException.internal("移入草稿箱失败：" + e.getMessage());
        }
        return new ArticleModels.UnpublishResponse(getDraft(normalized));
    }

    /** Promotes a local draft into content/posts. Does not publish it online. */
    public synchronized ArticleModels.DraftPublishResponse publishDraft(String id) {
        String normalized = normalizeExistingId(id);
        Path source = workspace.resolveInside(workspace.draftsDir(), normalized + ".md");
        if (!Files.isRegularFile(source)) {
            throw ApiException.notFound("DRAFT_NOT_FOUND", "草稿不存在：" + id);
        }
        Path target = workspace.resolveInside(workspace.postsDir(), normalized + ".md");
        if (Files.exists(target)) {
            throw ApiException.conflict("ARTICLE_EXISTS", "已存在同路径的已发布文章，请更换路径或先处理草稿：" + normalized);
        }
        FrontmatterService.Parsed parsed = readParsed(source);
        Map<String, Object> data = new LinkedHashMap<>(parsed.data());
        data.put("draft", false);
        String now = TimeUtils.nowFrontmatter();
        data.put("updated", now);
        String content = frontmatter.compose(data, parsed.body());
        try {
            Files.createDirectories(target.getParent());
            writeAtomically(target, content);
            backupAndDelete(source, "drafts/" + normalized + ".md");
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.internal("草稿转文章失败：" + e.getMessage());
        }
        return new ArticleModels.DraftPublishResponse(getPublished(normalized));
    }

    // ------------------------------------------------------------------ parsing

    private List<ArticleModels.ArticleDetail> scanPublished(Map<String, GitService.GitChange> changes) {
        List<ArticleModels.ArticleDetail> result = new ArrayList<>();
        if (!Files.isDirectory(workspace.postsDir())) {
            return result;
        }
        try (Stream<Path> stream = Files.walk(workspace.postsDir())) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted()
                    .forEach(file -> {
                        String id = idFor(file, workspace.postsDir());
                        if (isIgnoredTestPath(id)) {
                            return;
                        }
                        try {
                            result.add(read(file, id, "PUBLISHED", "repo", changes));
                        } catch (Exception e) {
                            // Never let one malformed file break the whole admin list.
                            result.add(broken(file, id, "PUBLISHED", "repo", e));
                        }
                    });
        } catch (IOException e) {
            throw ApiException.internal("读取文章目录失败：" + e.getMessage());
        }
        return result;
    }

    private List<ArticleModels.ArticleDetail> scanDrafts() {
        List<ArticleModels.ArticleDetail> result = new ArrayList<>();
        if (!Files.isDirectory(workspace.draftsDir())) {
            return result;
        }
        try (Stream<Path> stream = Files.walk(workspace.draftsDir())) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted()
                    .forEach(file -> {
                        String id = idFor(file, workspace.draftsDir());
                        try {
                            result.add(read(file, id, "DRAFT", "local", Map.of()));
                        } catch (Exception e) {
                            result.add(broken(file, id, "DRAFT", "local", e));
                        }
                    });
        } catch (IOException e) {
            throw ApiException.internal("读取草稿目录失败：" + e.getMessage());
        }
        return result;
    }

    private static String idFor(Path file, Path base) {
        String relative = base.relativize(file).toString().replace('\\', '/');
        return relative.substring(0, relative.length() - 3);
    }

    private static boolean isIgnoredTestPath(String id) {
        return id.equals("test") || id.equals("test.md");
    }

    private ArticleModels.ArticleDetail broken(Path file, String id, String status, String origin, Exception e) {
        String name = file.getFileName().toString();
        String title = name.endsWith(".md") ? name.substring(0, name.length() - 3) : name;
        return new ArticleModels.ArticleDetail(id, slug.slugify(title), title,
                BROKEN_DESCRIPTION_PREFIX + e.getMessage(), "", "", "", List.of("未分类"), List.of(), "tech", 0,
                status, origin, 0, 1, modifiedAt(file), null, null, null, true, "", null);
    }

    private ArticleModels.ArticleDetail read(Path file, String id, String status, String origin,
                                             Map<String, GitService.GitChange> changes) {
        FrontmatterService.Parsed parsed = readParsed(file);
        Map<String, Object> data = parsed.data();
        String body = parsed.body() == null ? "" : parsed.body();
        int words = markdown.wordCount(body);
        List<String> categories = stringList(data.get("categories"));
        if (categories.isEmpty()) {
            categories = List.of("未分类");
        }
        List<String> tags = stringList(data.get("tags"));
        String type = text(data.get("type"));
        if (!"story".equals(type)) {
            type = "tech";
        }
        boolean isPublished = "PUBLISHED".equals(status);
        String relativePath = "content/posts/" + id + ".md";
        GitService.GitChange change = isPublished ? changes.get(relativePath) : null;
        boolean needsPublish = !isPublished || change != null;
        String urlPath = isPublished ? slug.urlPathForPostId(id) : null;
        String publicUrl = isPublished ? workspace.publicUrlForPost(urlPath.substring(1)) : null;
        return new ArticleModels.ArticleDetail(
                id,
                slug.slugify(id.contains("/") ? id.substring(id.lastIndexOf('/') + 1) : id),
                textOrDefault(data.get("title"), id),
                text(data.get("description")),
                normalizeDateForDisplay(data.get("date")),
                normalizeDateForDisplay(data.get("updated")),
                text(data.get("image")),
                categories,
                tags,
                type,
                intValue(data.get("recommend"), 0),
                status,
                origin,
                words,
                markdown.readingMinutes(words),
                modifiedAt(file),
                change == null ? null : change.status(),
                urlPath,
                publicUrl,
                needsPublish,
                body,
                coverOf(data.get("cover"))
        );
    }

    private static Instant modifiedAt(Path file) {
        try {
            return Files.getLastModifiedTime(file).toInstant();
        } catch (IOException e) {
            return Instant.now();
        }
    }

    private FrontmatterService.Parsed readParsed(Path file) {
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            return frontmatter.parse(raw);
        } catch (IOException e) {
            throw ApiException.internal("读取文件失败：" + e.getMessage());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_FRONTMATTER", e.getMessage());
        }
    }

    private ArticleModels.Cover coverOf(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        String title = text(map.get("title"));
        String subtitle = text(map.get("subtitle"));
        String icon = text(map.get("icon"));
        Integer focus = null;
        Object rawFocus = map.get("focus");
        if (rawFocus instanceof Number n) {
            focus = n.intValue();
        } else if (rawFocus != null && !text(rawFocus).isBlank()) {
            try {
                focus = Integer.parseInt(text(rawFocus));
            } catch (NumberFormatException ignored) {
                focus = null;
            }
        }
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
            return ArticleModels.cleanList(List.of(s.split(",")));
        }
        return new ArrayList<>();
    }

    private static String text(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.format(DATE_TIME);
        }
        if (value instanceof ZonedDateTime zdt) {
            return zdt.toLocalDateTime().format(DATE_TIME);
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toLocalDateTime().format(DATE_TIME);
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant().atZone(TimeUtils.ZONE).toLocalDateTime().format(DATE_TIME);
        }
        return String.valueOf(value).strip();
    }

    private static String textOrDefault(Object value, String fallback) {
        String result = text(value);
        return result.isBlank() ? fallback : result;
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

    private String normalizeDateForDisplay(Object value) {
        String raw = text(value);
        if (raw.isBlank()) {
            return "";
        }
        try {
            return DATE_TIME.format(parseDate(raw));
        } catch (Exception e) {
            return raw;
        }
    }

    private static LocalDateTime parseDate(String raw) {
        String value = raw.strip();
        List<DateTimeFormatter> dateTimeFormats = List.of(
                DATE_TIME,
                DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"),
                DateTimeFormatter.ISO_LOCAL_DATE_TIME
        );
        for (DateTimeFormatter formatter : dateTimeFormats) {
            try {
                return LocalDateTime.parse(value, formatter);
            } catch (DateTimeParseException ignored) {
            }
        }
        try {
            return OffsetDateTime.parse(value).atZoneSameInstant(TimeUtils.ZONE).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE).atStartOfDay();
        } catch (DateTimeParseException ignored) {
        }
        throw new IllegalArgumentException("无法识别的日期：" + raw + "（建议格式 yyyy-MM-dd HH:mm:ss）");
    }

    // ------------------------------------------------------------------ metadata

    private Map<String, Object> buildMetadata(Map<String, Object> existing, ArticleModels.ArticleRequest request,
                                               String now, boolean draft) {
        Map<String, Object> data = new LinkedHashMap<>(existing);
        data.put("title", request.title().strip());
        putOrRemove(data, "description", request.description() == null ? "" : request.description().strip());
        String date = request.date() == null ? "" : request.date().strip();
        if (date.isEmpty()) {
            if (text(existing.get("date")).isBlank()) {
                date = now;
            } else {
                date = text(existing.get("date"));
            }
        }
        try {
            data.put("date", DATE_TIME.format(parseDate(date)));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_DATE", e.getMessage());
        }
        data.put("updated", now);
        putOrRemove(data, "image", request.image() == null ? "" : request.image().strip());
        if (request.type() == null || request.type().isBlank()) {
            data.put("type", "tech");
        } else {
            data.put("type", request.type());
        }
        List<String> categories = ArticleModels.cleanList(request.categories());
        data.put("categories", categories.isEmpty() ? List.of("未分类") : categories);
        data.put("tags", ArticleModels.cleanList(request.tags()));
        int recommend = request.recommend() == null ? 0 : request.recommend();
        if (recommend > 0) {
            data.put("recommend", recommend);
        } else {
            data.remove("recommend");
        }
        if (request.cover() != null) {
            Map<String, Object> cover = new LinkedHashMap<>();
            cover.put("title", request.cover().title().strip());
            cover.put("subtitle", request.cover().subtitle().strip());
            cover.put("icon", request.cover().icon().strip());
            if (request.cover().focus() != null) {
                cover.put("focus", request.cover().focus());
            }
            data.put("cover", cover);
        } else {
            data.remove("cover");
        }
        if (draft) {
            data.put("draft", true);
        } else {
            data.put("draft", false);
        }
        // readingTime is generated by the blog at build time; drop stale values so it is recalculated.
        data.remove("readingTime");
        return data;
    }

    private static void putOrRemove(Map<String, Object> data, String key, String value) {
        if (value == null || value.isBlank()) {
            data.remove(key);
        } else {
            data.put(key, value);
        }
    }

    // ------------------------------------------------------------------ ids and files

    private String normalizeExistingId(String id) {
        if (id == null || id.isBlank()) {
            throw ApiException.badRequest("INVALID_ID", "文章路径不能为空");
        }
        String value = id.replace('\\', '/').strip();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        if (value.endsWith(".md")) {
            value = value.substring(0, value.length() - 3);
        }
        validateId(value);
        return value;
    }

    private String normalizeIdForCreate(String id, String title) {
        String value = id == null ? "" : id.replace('\\', '/').strip();
        if (value.startsWith("/")) {
            throw ApiException.badRequest("INVALID_ID", "文章路径必须是相对路径，不能以 / 开头");
        }
        if (value.endsWith(".md")) {
            value = value.substring(0, value.length() - 3);
        }
        if (value.isBlank()) {
            value = generateId(title);
        }
        validateId(value);
        if (isIgnoredTestPath(value)) {
            throw ApiException.badRequest("INVALID_ID", "路径 test 被 .gitignore 忽略，不能用于文章");
        }
        return value;
    }

    private String generateId(String title) {
        String year = String.valueOf(java.time.Year.now(TimeUtils.ZONE).getValue());
        String slugged = slug.slugify(title == null ? "" : title);
        if (slugged.isBlank()) {
            slugged = "post-" + LocalDateTime.now(TimeUtils.ZONE).format(DateTimeFormatter.ofPattern("MMdd-HHmmss"));
        }
        String candidate = year + "/" + slugged;
        int suffix = 2;
        while (Files.exists(workspace.postsDir().resolve(candidate + ".md"))
                || Files.exists(workspace.draftsDir().resolve(candidate + ".md"))) {
            candidate = year + "/" + slugged + "-" + suffix;
            suffix++;
        }
        return candidate;
    }

    private static void validateId(String value) {
        if (value.isBlank() || value.length() > 200 || !SAFE_ID.matcher(value).matches()) {
            throw ApiException.badRequest("INVALID_ID", "文章路径不合法：不能为空、不能包含 ..、反斜杠或控制字符");
        }
        for (String segment : value.split("/")) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..") || segment.startsWith(".")
                    || segment.startsWith("~") || segment.endsWith(".") || segment.endsWith(" ")) {
                throw ApiException.badRequest("INVALID_ID", "文章路径的每一段不能为空、不能以点开头或以点/空格结尾");
            }
            if (segment.length() > 100) {
                throw ApiException.badRequest("INVALID_ID", "文章路径的单个目录名过长");
            }
        }
    }

    private void writeAtomically(Path target, String content) {
        try {
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), ".blog-platform-", ".tmp");
            try {
                Files.writeString(temp, content, StandardCharsets.UTF_8);
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw ApiException.internal("保存文件失败：" + e.getMessage());
        }
    }

    private void backupAndDelete(Path file, String relativeName) {
        try {
            Path backup = workspace.dataDir().resolve("trash")
                    .resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").format(LocalDateTime.now(TimeUtils.ZONE)))
                    .resolve(relativeName);
            Files.createDirectories(backup.getParent());
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            Files.delete(file);
        } catch (IOException e) {
            throw ApiException.internal("删除文件失败：" + e.getMessage());
        }
    }

    private static String nullToEmpty(String value) {
        return Objects.requireNonNullElse(value, "");
    }
}
