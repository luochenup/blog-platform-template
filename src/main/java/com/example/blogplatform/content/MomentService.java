package com.example.blogplatform.content;

import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.common.TimeUtils;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.WorkspaceService;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 说说 / 生活手记：直接读写博客的 content/novel/*.md（Nuxt Content collection "novel"，
 * 对应博客的 /novel 页面）。保存后进入待发布变更，由发布中心统一上线。
 */
@Service
public class MomentService {

    private static final Pattern SAFE_ID = Pattern.compile("^[^/\\\\\\x00-\\x1F]+(?:/[^/\\\\\\x00-\\x1F]+)*$");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter DISPLAY_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final List<String> MOMENT_FIELDS = List.of(
            "title", "description", "date", "updated", "mood", "weather", "location",
            "tags", "image", "video", "videoPosters", "content"
    );

    private final WorkspaceService workspace;
    private final FrontmatterService frontmatter;
    private final GitService git;

    public MomentService(WorkspaceService workspace, FrontmatterService frontmatter, GitService git) {
        this.workspace = workspace;
        this.frontmatter = frontmatter;
        this.git = git;
    }

    // ------------------------------------------------------------------ queries

    public MomentModels.MomentList list(String q, String tag, String sort, int page, int size) {
        return list(q, tag, sort, page, size, git.statusByPath());
    }

    /** Same as {@link #list} but reuses a working-tree status map already read for this request. */
    public MomentModels.MomentList list(String q, String tag, String sort, int page, int size,
                                        Map<String, GitService.GitChange> changes) {
        List<MomentModels.Moment> all = scan(changes);
        String keyword = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        String tagFilter = tag == null ? "" : tag.strip();
        List<MomentModels.Moment> filtered = all.stream()
                .filter(m -> keyword.isEmpty() || matches(m, keyword))
                .filter(m -> tagFilter.isEmpty() || m.tags().contains(tagFilter))
                .sorted(comparator(sort))
                .toList();
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(1, page);
        int from = Math.min((safePage - 1) * safeSize, filtered.size());
        int to = Math.min(from + safeSize, filtered.size());
        Set<String> tags = new LinkedHashSet<>();
        for (MomentModels.Moment m : all) {
            tags.addAll(m.tags());
        }
        return new MomentModels.MomentList(filtered.subList(from, to), filtered.size(), safePage, safeSize,
                new ArrayList<>(tags), all.size());
    }

    /** All moments sorted by the requested order, sharing one status map and one directory scan. */
    public List<MomentModels.Moment> all(String sort, Map<String, GitService.GitChange> changes) {
        return scan(changes == null ? Map.of() : changes).stream()
                .sorted(comparator(sort))
                .toList();
    }

    private boolean matches(MomentModels.Moment m, String keyword) {
        return contains(m.title(), keyword) || contains(m.content(), keyword) || contains(m.id(), keyword)
                || contains(m.location(), keyword) || contains(m.mood(), keyword) || contains(m.weather(), keyword)
                || contains(m.description(), keyword)
                || m.tags().stream().anyMatch(t -> contains(t, keyword));
    }

    private static boolean contains(String value, String keyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(keyword);
    }

    private Comparator<MomentModels.Moment> comparator(String sort) {
        String value = sort == null ? "date_desc" : sort;
        Comparator<MomentModels.Moment> byDate = Comparator.comparing(m -> parseSortDate(m.date()));
        return switch (value) {
            case "date_asc" -> byDate.thenComparing(MomentModels.Moment::id);
            case "updated_desc" -> Comparator.comparing((MomentModels.Moment m) -> nullToEmpty(m.updated()))
                    .thenComparing(m -> nullToEmpty(m.date())).reversed();
            default -> byDate.reversed().thenComparing(MomentModels.Moment::id);
        };
    }

    private static LocalDateTime parseSortDate(String raw) {
        try {
            return parseDateTime(raw);
        } catch (Exception e) {
            return LocalDateTime.MIN;
        }
    }

    public MomentModels.Moment get(String id) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.momentsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("MOMENT_NOT_FOUND", "说说不存在：" + id);
        }
        return read(file, normalized, git.statusByPath());
    }

    // ------------------------------------------------------------------ writes

    /**
     * Creates a new moment. The file name is derived from the moment date
     * (yyyy-MM-dd-HHmm), with a numeric suffix when several share a minute.
     */
    public synchronized MomentModels.Moment create(MomentModels.MomentRequest request) {
        Map<String, Object> data = buildMetadata(new LinkedHashMap<>(), request, null);
        String normalized = generateId(text(data.get("date")));
        Path file = workspace.resolveInside(workspace.momentsDir(), normalized + ".md");
        String body = request.body() == null ? "" : request.body();
        writeAtomically(file, compose(data, body));
        return get(normalized);
    }

    public synchronized MomentModels.Moment update(String id, MomentModels.MomentRequest request) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.momentsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("MOMENT_NOT_FOUND", "说说不存在：" + id);
        }
        FrontmatterService.Parsed existing = readParsed(file);
        Map<String, Object> data = buildMetadata(existing.data(), request, existing.body());
        String body = request.body() == null ? (existing.body() == null ? "" : existing.body()) : request.body();
        writeAtomically(file, compose(data, body));
        return get(normalized);
    }

    public synchronized MomentModels.DeleteResponse delete(String id) {
        String normalized = normalizeExistingId(id);
        Path file = workspace.resolveInside(workspace.momentsDir(), normalized + ".md");
        if (!Files.isRegularFile(file)) {
            throw ApiException.notFound("MOMENT_NOT_FOUND", "说说不存在：" + id);
        }
        try {
            Path backup = workspace.dataDir().resolve("trash")
                    .resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").format(LocalDateTime.now(TimeUtils.ZONE)))
                    .resolve("content/novel/" + normalized + ".md");
            Files.createDirectories(backup.getParent());
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            Files.delete(file);
        } catch (IOException e) {
            throw ApiException.internal("删除说说失败：" + e.getMessage());
        }
        return new MomentModels.DeleteResponse(true, normalized);
    }

    // ------------------------------------------------------------------ read helpers

    private List<MomentModels.Moment> scan(Map<String, GitService.GitChange> changes) {
        List<MomentModels.Moment> result = new ArrayList<>();
        Path dir = workspace.momentsDir();
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted()
                    .forEach(file -> {
                        String id = idFor(file);
                        try {
                            result.add(read(file, id, changes));
                        } catch (Exception e) {
                            // One malformed file must never break the whole list.
                            result.add(broken(file, id, e));
                        }
                    });
        } catch (IOException e) {
            throw ApiException.internal("读取说说目录失败：" + e.getMessage());
        }
        return result;
    }

    private static String idFor(Path file) {
        String relative = file.getFileName().toString();
        return relative.substring(0, relative.length() - 3);
    }

    private MomentModels.Moment broken(Path file, String id, Exception e) {
        return new MomentModels.Moment(id, id, "这条说说的 front matter 解析失败：" + e.getMessage(),
                "", "", "", "", "", "", List.of(), "", List.of(), List.of(), "",
                null, true, modifiedAt(file), "/novel", publicUrl(""));
    }

    private MomentModels.Moment read(Path file, String id, Map<String, GitService.GitChange> changes) {
        FrontmatterService.Parsed parsed = readParsed(file);
        Map<String, Object> data = parsed.data();
        String relativePath = "content/novel/" + id + ".md";
        GitService.GitChange change = changes.get(relativePath);
        String date = normalizeDateText(data.get("date"));
        return new MomentModels.Moment(
                id,
                text(data.get("title")),
                text(data.get("content")),
                text(data.get("description")),
                date,
                normalizeDateText(data.get("updated")),
                text(data.get("location")),
                text(data.get("mood")),
                text(data.get("weather")),
                stringList(data.get("tags")),
                text(data.get("image")),
                stringList(data.get("video")),
                stringList(data.get("videoPosters")),
                parsed.body() == null ? "" : parsed.body(),
                change == null ? null : change.status(),
                change != null,
                modifiedAt(file),
                publicPath(date),
                publicUrl(date)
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
            return frontmatter.parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw ApiException.internal("读取说说失败：" + e.getMessage());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_FRONTMATTER", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ write helpers

    /**
     * Builds front matter from an existing map + request. A null field in the
     * request means "leave the existing value untouched"; an empty value clears
     * the field. This keeps unknown fields (video, hideInfo, cover_revert, …)
     * intact even when the editor only sends the common fields.
     */
    private Map<String, Object> buildMetadata(Map<String, Object> existing, MomentModels.MomentRequest request,
                                               String existingBody) {
        Map<String, Object> data = new LinkedHashMap<>(existing);
        if (request.title() != null) {
            putOrRemove(data, "title", request.title().strip());
        }
        if (request.content() != null) {
            data.put("content", request.content().strip());
        }
        if (request.description() != null) {
            putOrRemove(data, "description", request.description().strip());
        }
        String now = LocalDateTime.now(TimeUtils.ZONE).format(DATE_TIME);
        if (request.date() != null && !request.date().strip().isEmpty()) {
            data.put("date", formatDateForFrontmatter(request.date().strip()));
        } else if (normalizeDateText(existing.get("date")).isBlank()) {
            data.put("date", now);
        }
        data.put("updated", now);
        if (request.mood() != null) {
            putOrRemove(data, "mood", request.mood().strip());
        }
        if (request.weather() != null) {
            putOrRemove(data, "weather", request.weather().strip());
        }
        if (request.location() != null) {
            putOrRemove(data, "location", request.location().strip());
        }
        if (request.tags() != null) {
            List<String> tags = MomentModels.cleanList(request.tags());
            if (tags.isEmpty()) {
                data.remove("tags");
            } else {
                data.put("tags", tags);
            }
        }
        if (request.image() != null) {
            putOrRemove(data, "image", request.image().strip());
        }
        if (request.video() != null) {
            List<String> video = MomentModels.cleanList(request.video());
            if (video.isEmpty()) {
                data.remove("video");
            } else {
                data.put("video", video);
            }
        }
        if (request.videoPosters() != null) {
            List<String> posters = MomentModels.cleanList(request.videoPosters());
            if (posters.isEmpty()) {
                data.remove("videoPosters");
            } else {
                data.put("videoPosters", posters);
            }
        }
        return data;
    }

    private String compose(Map<String, Object> data, String body) {
        String composed = frontmatter.compose(data, body);
        if (body == null || body.isBlank()) {
            composed = composed.stripTrailing() + "\n";
        }
        return composed;
    }

    private static void putOrRemove(Map<String, Object> data, String key, String value) {
        if (value == null || value.isBlank()) {
            data.remove(key);
        } else {
            data.put(key, value);
        }
    }

    private void writeAtomically(Path target, String content) {
        try {
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), ".moment-", ".tmp");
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
            throw ApiException.internal("保存说说失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ ids / dates / text

    /** Generates an id like 2026-12-20-0115 from the moment date, appending a suffix on collision. */
    private String generateId(String date) {
        LocalDateTime parsed;
        try {
            parsed = parseDateTime(date);
        } catch (Exception e) {
            parsed = LocalDateTime.now(TimeUtils.ZONE);
        }
        String base = parsed.format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm"));
        String candidate = base;
        int suffix = 2;
        while (Files.exists(workspace.momentsDir().resolve(candidate + ".md"))) {
            candidate = base + "-" + suffix;
            suffix++;
        }
        return candidate;
    }

    private String normalizeExistingId(String id) {
        if (id == null || id.isBlank()) {
            throw ApiException.badRequest("INVALID_ID", "说说路径不能为空");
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

    private static void validateId(String value) {
        if (value.isBlank() || value.length() > 200 || !SAFE_ID.matcher(value).matches()) {
            throw ApiException.badRequest("INVALID_ID", "说说路径不合法：不能为空、不能包含 ..、反斜杠或控制字符");
        }
        for (String segment : value.split("/")) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..") || segment.startsWith(".")
                    || segment.startsWith("~") || segment.endsWith(".") || segment.endsWith(" ")) {
                throw ApiException.badRequest("INVALID_ID", "说说路径的每一段不能为空、不能以点开头或以点/空格结尾");
            }
            if (segment.length() > 100) {
                throw ApiException.badRequest("INVALID_ID", "说说路径的单个目录名过长");
            }
        }
    }

    private static String normalizeDateText(Object value) {
        if (value == null) {
            return "";
        }
        try {
            LocalDateTime parsed = parseDateTime(String.valueOf(text(value)));
            return parsed.format(DATE_TIME);
        } catch (Exception ignored) {
            return text(value);
        }
    }

    private static String formatDateForFrontmatter(String raw) {
        try {
            return parseDateTime(raw).format(DATE_TIME);
        } catch (DateTimeParseException | IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_DATE", "无法识别的日期：" + raw + "（建议格式 yyyy-MM-dd HH:mm 或 yyyy-MM-dd）");
        }
    }

    private static LocalDateTime parseDateTime(String raw) {
        String value = raw == null ? "" : raw.strip();
        List<DateTimeFormatter> formats = List.of(
                DATE_TIME,
                DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
                DateTimeFormatter.ISO_LOCAL_DATE_TIME
        );
        for (DateTimeFormatter formatter : formats) {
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
        throw new IllegalArgumentException("无法识别的日期：" + raw);
    }

    private static String publicPath(String date) {
        String stamp = dateStamp(date);
        return stamp.isEmpty() ? "/novel" : "/novel#moment-date-" + stamp;
    }

    private String publicUrl(String date) {
        String base = trimTrailingSlash(workspace.properties().getSiteUrl());
        String path = publicPath(date);
        return base + path;
    }

    private static String dateStamp(String date) {
        if (date == null || date.isBlank()) {
            return "";
        }
        try {
            return parseDateTime(date).format(DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (Exception e) {
            String value = date.strip();
            return value.length() >= 10 ? value.substring(0, 10) : "";
        }
    }

    private static String trimTrailingSlash(String value) {
        if (value == null) {
            return "";
        }
        String result = value.strip();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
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
            return MomentModels.cleanList(List.of(s.split(",")));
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

    private static String nullToEmpty(String value) {
        return Objects.requireNonNullElse(value, "");
    }
}
