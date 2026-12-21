package com.example.blogplatform.imports;

import com.example.blogplatform.common.TimeUtils;
import com.example.blogplatform.content.FrontmatterService;
import com.example.blogplatform.content.MarkdownService;
import com.example.blogplatform.content.SlugService;
import com.example.blogplatform.imports.ImportModels.ImportOptions;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.TextNode;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses imported articles (Markdown / HTML / TXT) into the normalized shape used by
 * {@link ImportService}. See docs/API.md (2c. 文章导入) and README「文章导入中心」.
 *
 * <p>The parser is intentionally forgiving: malformed front matter, odd dates, empty files
 * and broken encodings degrade to sensible defaults with friendly Chinese warnings instead
 * of throwing.</p>
 */
@Service
public class ImportParser {

    private static final DateTimeFormatter OUT_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter POST_STAMP = DateTimeFormatter.ofPattern("MMdd-HHmm");

    private static final Charset GB18030 = Charset.forName("GB18030");

    // ------------------------------------------------------------------ aliases

    private static final String[] TITLE_KEYS = {"title"};
    private static final String[] DESCRIPTION_KEYS = {"description", "summary", "excerpt", "abstract", "intro"};
    private static final String[] DATE_KEYS = {"date", "pubdate", "published", "publishedat", "published_at",
            "created", "createdat", "created_at", "publishdate", "datetime"};
    private static final String[] UPDATED_KEYS = {"updated", "lastmod", "lastmodified", "last_modified",
            "modified", "updatedat", "updated_at"};
    private static final String[] IMAGE_KEYS = {"image", "thumbnail", "thumb", "featured_image", "featuredimage",
            "hero", "banner", "ogimage", "coverimage", "cover_image"};
    private static final String[] CATEGORY_KEYS = {"categories", "category", "cats"};
    private static final String[] TAG_KEYS = {"tags", "tag", "keywords"};
    private static final String[] RECOMMEND_KEYS = {"recommend", "featured", "pinned", "sticky", "top", "weight"};
    private static final String[] SLUG_KEYS = {"slug", "permalink", "url"};

    /** Every key that is an alias/known field and therefore must not be copied as "unknown". */
    private static final Set<String> RECOGNIZED_KEYS = Set.of(
            "title", "description", "summary", "excerpt", "abstract", "intro",
            "date", "pubdate", "published", "publishedat", "published_at", "created", "createdat",
            "created_at", "publishdate", "datetime",
            "updated", "lastmod", "lastmodified", "last_modified", "modified", "updatedat", "updated_at",
            "image", "thumbnail", "thumb", "featured_image", "featuredimage", "hero", "banner",
            "ogimage", "coverimage", "cover_image",
            "cover", "categories", "category", "cats", "tags", "tag", "keywords", "type",
            "recommend", "featured", "pinned", "sticky", "top", "weight", "draft",
            "slug", "permalink", "url", "readingtime", "reading_time", "layout"
    );

    private static final Set<String> GENERIC_NAMES = Set.of("index", "readme", "untitled", "post", "article");

    // ------------------------------------------------------------------ patterns

    private static final Pattern H1_LINE = Pattern.compile("^ {0,3}#[ \\t]+(.*?)[ \\t]*$");
    private static final Pattern MORE_MARKER = Pattern.compile("(?i)<!--\\s*more\\s*-->");
    private static final Pattern HTML_COMMENT = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern OBS_EMBED = Pattern.compile("!\\[\\[([^\\]\\n]+?)\\]\\]");
    private static final Pattern OBS_LINK = Pattern.compile("(?<!!)\\[\\[([^\\]\\n]+?)\\]\\]");
    private static final Pattern OBS_COMMENT = Pattern.compile("%%[\\s\\S]*?%%");
    private static final Pattern HEXO_ASSET_IMG = Pattern.compile(
            "\\{%-?\\s*asset_img\\s+(\\S+)(?:\\s+[\"']([^\"']*)[\"'])?\\s*-?%\\}");
    private static final Pattern HEXO_ASSET_PATH = Pattern.compile("\\{%-?\\s*asset_path\\s+(\\S+)\\s*-?%\\}");
    private static final Pattern HEXO_ANY = Pattern.compile("\\{%[\\s\\S]*?%\\}");

    private static final Pattern INLINE_CODE = Pattern.compile("`+[^`]*`+");
    private static final Pattern MD_IMAGE_INLINE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern MD_IMAGE_REF = Pattern.compile("!\\[[^\\]]*\\]\\[[^\\]]*\\]");
    private static final Pattern MD_LINK_INLINE = Pattern.compile("\\[([^\\]]*)\\]\\([^)]*\\)");
    private static final Pattern MD_LINK_REF = Pattern.compile("\\[([^\\]]*)\\]\\[[^\\]]*\\]");

    private static final Pattern FILE_DATE_SEP = Pattern.compile("^(\\d{4})[-_.](\\d{1,2})[-_.](\\d{1,2})");
    private static final Pattern FILE_DATE_COMPACT = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})");
    private static final Pattern DATE_PREFIX_SEP = Pattern.compile("^\\d{4}[-_.]\\d{1,2}[-_.]\\d{1,2}[-_. ]*");
    private static final Pattern DATE_PREFIX_COMPACT = Pattern.compile("^\\d{8}[-_. ]*");

    private static final Pattern MDX_IMPORT_EXPORT = Pattern.compile("(?m)^[ \\t]*(?:import|export)\\s");
    private static final Pattern MDX_JSX = Pattern.compile("<[A-Z][A-Za-z0-9_.]*(?:\\s[^>]*)?/?>|</[A-Z][A-Za-z0-9_.]*>");

    private static final Pattern BODY_TAG = Pattern.compile("(?<![\\p{L}\\p{N}_/#&])#([\\p{L}_][\\p{L}\\p{N}_\\-/]*)");

    private static final Pattern HTML_SRC = Pattern.compile(
            "(?is)(?:^|\\s)src\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");
    private static final Pattern HTML_TAG = Pattern.compile("(?is)<[a-zA-Z!/][^>]*>");

    private static final Pattern REF_DEF = Pattern.compile(
            "^ {0,3}\\[([^\\]\\n]+)\\]:[ \\t]*(?:<([^>\\n]*)>|(\\S+))"
                    + "(?:[ \\t]+(?:\"[^\"\\n]*\"|'[^'\\n]*'|\\([^)\\n]*\\)))?[ \\t]*$");

    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^[ \\t]*\\|?[ \\t:|-]*-[ \\t:|-]*\\|?[ \\t]*$");

    private static final List<DateTimeFormatter> DATE_TIME_FORMATS = List.of(
            strict("uuuu-MM-dd HH:mm:ss"),
            strict("uuuu-MM-dd HH:mm"),
            strict("uuuu-MM-dd'T'HH:mm:ss"),
            strict("uuuu-MM-dd'T'HH:mm"),
            strict("uuuu-MM-dd HH:mm:ss.SSS"),
            strict("uuuu/MM/dd HH:mm:ss"),
            strict("uuuu/MM/dd HH:mm"),
            strict("uuuu.MM.dd HH:mm:ss"),
            strict("uuuu.MM.dd HH:mm"),
            strict("uuuu年MM月dd日 HH:mm:ss"),
            strict("uuuu年MM月dd日 HH:mm")
    );

    private static final List<DateTimeFormatter> DATE_ONLY_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            strict("uuuu/MM/dd"),
            strict("uuuu.MM.dd"),
            strict("uuuu年MM月dd日"),
            strict("uuuuMMdd"),
            DateTimeFormatter.BASIC_ISO_DATE
    );

    private static final List<DateTimeFormatter> OFFSET_FORMATS = List.of(
            strict("uuuu-MM-dd HH:mm:ss xx"),
            strict("uuuu-MM-dd HH:mm:ss xxx"),
            strict("uuuu-MM-dd HH:mm xx"),
            strict("uuuu-MM-dd HH:mm xxx"),
            strict("uuuu-MM-dd'T'HH:mm:ssxx"),
            strict("uuuu-MM-dd'T'HH:mm:ssxxx"),
            strict("uuuu-MM-dd'T'HH:mm:ss xx"),
            strict("uuuu-MM-dd'T'HH:mm:ss xxx"),
            strict("uuuu-MM-dd HH:mm:ssX"),
            strict("uuuu-MM-dd'T'HH:mm:ssX"),
            strict("uuuu-MM-dd HH:mm:ssXXX"),
            strict("uuuu-MM-dd'T'HH:mm:ssXXX")
    );

    private final FrontmatterService frontmatter;
    private final SlugService slugService;
    private final MarkdownService markdownService;

    public ImportParser(FrontmatterService frontmatter, SlugService slugService, MarkdownService markdownService) {
        this.frontmatter = frontmatter;
        this.slugService = slugService;
        this.markdownService = markdownService;
    }

    /**
     * Result of parsing one candidate file.
     *
     * @param format     "markdown" | "html" | "text" (the original source format)
     * @param metadata   normalized metadata + preserved unknown front matter fields
     * @param body       cleaned Markdown body (may have a duplicate leading H1 removed)
     * @param slugHint   path hint from slug / permalink / url, or ""
     * @param draftFlag  whether the source marks itself as a draft
     * @param sources    human-readable field provenance notes
     * @param warnings   human-readable non-fatal warnings
     */
    public record ParsedDocument(
            String format,
            Map<String, Object> metadata,
            String body,
            String slugHint,
            boolean draftFlag,
            List<String> sources,
            List<String> warnings
    ) {
    }

    // ------------------------------------------------------------------ decoding

    /**
     * Decodes raw bytes: recognizes UTF-8 / UTF-16LE / UTF-16BE BOMs, then falls back from a
     * strict UTF-8 decode to a strict GB18030 decode, and finally to UTF-8 with replacement.
     */
    public String decodeText(byte[] bytes, List<String> warnings) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        String decoded;
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            decoded = new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        } else if (startsWith(bytes, 0xFF, 0xFE)) {
            decoded = new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        } else if (startsWith(bytes, 0xFE, 0xFF)) {
            decoded = new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        } else {
            String utf8 = strictDecode(bytes, 0, bytes.length, StandardCharsets.UTF_8);
            if (utf8 != null) {
                return stripBom(utf8);
            }
            String gb = strictDecode(bytes, 0, bytes.length, GB18030);
            if (gb != null) {
                addWarning(warnings, "检测到非 UTF-8 编码，已按 GB18030 解码");
                return stripBom(gb);
            }
            addWarning(warnings, "文件编码无法识别，已按 UTF-8 容错解码，部分字符可能显示异常");
            return stripBom(new String(bytes, StandardCharsets.UTF_8));
        }
        return stripBom(decoded);
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String strictDecode(byte[] bytes, int offset, int length, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ parse

    public ParsedDocument parse(String fileName, String rawText, Instant lastModified, ImportOptions options) {
        ImportOptions opts = normalizeOptions(options);
        boolean inferMetadata = !Boolean.FALSE.equals(opts.inferMetadata());
        boolean extractDescription = !Boolean.FALSE.equals(opts.extractDescription());
        boolean stripTitleHeading = !Boolean.FALSE.equals(opts.stripTitleHeading());

        String name = fileName == null ? "" : fileName;
        String text = normalizeText(rawText);
        String ext = extensionOf(name);
        String format = formatOf(ext);

        List<String> warnings = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        Map<String, Object> frontMatter = new LinkedHashMap<>();

        String body;
        String presetTitle = "";
        String presetTitleSource = "";
        String presetDescription = "";
        String presetDescriptionSource = "";
        String moreSource = null;
        boolean fromText = "text".equals(format);
        boolean fromHtml = "html".equals(format);

        try {
            if (fromHtml) {
                HtmlResult hr = extractHtml(text);
                body = hr.body();
                presetTitle = hr.title();
                presetTitleSource = hr.titleSource();
                presetDescription = hr.description();
                if (!presetDescription.isBlank()) {
                    presetDescriptionSource = "摘要来自 HTML meta 描述";
                }
                if (hr.converted()) {
                    warnings.add("已从 HTML 转换为 Markdown，复杂排版可能被简化");
                }
            } else if (fromText) {
                TextResult tr = extractText(text);
                presetTitle = tr.title();
                if (!presetTitle.isBlank()) {
                    presetTitleSource = "标题来自 TXT 首行";
                }
                body = tr.body();
            } else {
                try {
                    FrontmatterService.Parsed parsed = frontmatter.parse(text);
                    if (parsed != null) {
                        if (parsed.data() != null) {
                            frontMatter = new LinkedHashMap<>(parsed.data());
                        }
                        body = parsed.body() == null ? "" : parsed.body();
                    } else {
                        body = text;
                    }
                } catch (RuntimeException | StackOverflowError e) {
                    warnings.add("Front Matter 解析失败，已按普通 Markdown 处理");
                    frontMatter = new LinkedHashMap<>();
                    body = text;
                }
                if ("mdx".equals(ext) && hasMdxSyntax(body)) {
                    warnings.add("检测到 MDX 的 import/export 或 JSX 语法，已按 Markdown 处理，相关组件可能无法正常渲染");
                }
                body = normalizeText(body);
                int moreIndex = findOutsideCode(body, MORE_MARKER);
                if (moreIndex >= 0) {
                    moreSource = body.substring(0, moreIndex);
                }
                boolean[] obsidianChanged = {false};
                body = transformOutsideCode(body, chunk -> convertObsidian(chunk, obsidianChanged));
                if (obsidianChanged[0]) {
                    warnings.add("已转换 Obsidian 语法");
                }
                boolean[] hexoLeft = {false};
                body = transformOutsideCode(body, chunk -> convertHexo(chunk, hexoLeft));
                if (hexoLeft[0]) {
                    warnings.add("存在未识别的 Hexo 标签，已原样保留");
                }
                body = transformOutsideCode(body, chunk -> MORE_MARKER.matcher(chunk).replaceAll(""));
            }
        } catch (RuntimeException e) {
            // Final safety net: never let a weird document escape as an exception.
            warnings.add("解析过程中出现异常，已按普通文本处理");
            return fallbackDocument(format, name, text, warnings);
        }

        Map<String, Object> ci = caseInsensitive(frontMatter);
        String baseName = baseName(name);

        // ---- title
        String title;
        boolean titleFromH1 = false;
        String fmTitle = scalarText(firstPresent(ci, TITLE_KEYS));
        if (!presetTitle.isBlank()) {
            title = collapseWhitespace(presetTitle);
            if (!presetTitleSource.isBlank()) {
                sources.add(presetTitleSource);
            }
        } else if (!fmTitle.isBlank()) {
            title = collapseWhitespace(fmTitle);
            sources.add("标题来自 front matter");
        } else {
            String h1 = fromText ? null : firstH1(body);
            if (h1 != null && !h1.isBlank()) {
                title = collapseWhitespace(h1);
                titleFromH1 = true;
                sources.add("标题来自正文 H1");
            } else {
                String fnTitle = titleFromFileName(baseName);
                if (!fnTitle.isBlank()) {
                    title = fnTitle;
                    sources.add("标题来自文件名");
                } else {
                    title = "未命名文章";
                    sources.add("标题未识别，使用默认标题");
                }
            }
        }

        // ---- strip a leading duplicate H1
        if (stripTitleHeading) {
            StripResult strip = stripLeadingTitleH1(body, title, titleFromH1);
            if (strip.removed()) {
                body = strip.body();
                warnings.add("已移除与标题重复的正文 H1");
            }
        }
        body = trimBlankEdges(body);

        // ---- description
        String fmDescription = scalarText(firstPresent(ci, DESCRIPTION_KEYS));
        String description = "";
        if (!presetDescription.isBlank()) {
            description = presetDescription.strip();
            if (!presetDescriptionSource.isBlank()) {
                sources.add(presetDescriptionSource);
            }
        } else if (!fmDescription.isBlank()) {
            description = fmDescription.strip();
            sources.add("摘要来自 front matter");
        } else if (extractDescription) {
            String auto = "";
            if (moreSource != null && !moreSource.isBlank()) {
                auto = extractDescription(moreSource, 160);
            }
            if (auto.isBlank()) {
                auto = extractDescription(body, 160);
            }
            if (!auto.isBlank()) {
                description = auto;
                sources.add("摘要自动提取自正文");
            }
        }

        // ---- date / updated
        String date = "";
        Object rawDate = firstDateValue(ci);
        if (rawDate != null) {
            String formatted = formatDateValue(rawDate);
            if (formatted != null) {
                date = formatted;
                sources.add("日期来自 front matter");
            } else {
                warnings.add("无法解析日期「" + displayValue(rawDate) + "」，已按缺失处理");
            }
        }
        if (date.isEmpty() && inferMetadata) {
            String fromName = dateFromFileName(baseName);
            if (fromName != null) {
                date = fromName;
                sources.add("日期来自文件名");
            } else if (lastModified != null) {
                date = OUT_DATE.format(LocalDateTime.ofInstant(lastModified, TimeUtils.ZONE));
                sources.add("日期来自文件修改时间");
            }
        }

        String updated = "";
        Object rawUpdated = firstPresent(ci, UPDATED_KEYS);
        if (rawUpdated != null && !(rawUpdated instanceof Boolean)) {
            String formatted = formatDateValue(rawUpdated);
            if (formatted != null) {
                updated = formatted;
            } else {
                warnings.add("更新日期「" + displayValue(rawUpdated) + "」无法解析，已忽略");
            }
        }

        // ---- draft / type / recommend
        boolean draftFlag = isTruthy(ci.get("draft")) || isExplicitFalse(ci.get("published"));
        String type = "tech";
        Object rawType = firstPresent(ci, "type");
        if (rawType != null) {
            String t = scalarText(rawType).strip().toLowerCase(Locale.ROOT);
            if (t.equals("story") || t.contains("随笔") || t.contains("故事") || t.contains("生活")) {
                type = "story";
            }
            sources.add("类型来自 front matter");
        }
        int recommend = normalizeRecommend(firstPresent(ci, RECOMMEND_KEYS));

        // ---- categories / tags (+ Obsidian tags fallback)
        List<String> categories = cleanTerms(firstPresent(ci, CATEGORY_KEYS), 10, 30);
        List<String> tags = cleanTerms(firstPresent(ci, TAG_KEYS), 20, 30);
        if (tags.isEmpty() && !fromText) {
            List<String> bodyTags = extractObsidianTags(body, 8);
            if (!bodyTags.isEmpty()) {
                tags = bodyTags;
                warnings.add("已从正文识别标签");
                sources.add("标签来自正文 #标签");
            }
        }

        // ---- image / cover
        String image = imageValue(firstPresent(ci, IMAGE_KEYS));
        Object rawCover = ci.get("cover");
        Map<String, Object> cover = null;
        if (rawCover instanceof Map<?, ?> rawMap) {
            Map<String, Object> coverMap = caseInsensitiveMap(rawMap);
            boolean hasCoverFields = coverMap.containsKey("title")
                    || coverMap.containsKey("subtitle")
                    || coverMap.containsKey("icon");
            if (hasCoverFields) {
                cover = buildCover(coverMap, title, description);
            }
            if (image.isEmpty()) {
                image = extractImageFromMap(coverMap);
            }
        } else if (rawCover instanceof CharSequence cs && !cs.toString().isBlank()) {
            if (image.isEmpty()) {
                image = cs.toString().strip();
            }
        }

        // ---- slug hint
        String slugHint = normalizeSlugHint(scalarText(firstPresent(ci, SLUG_KEYS)));
        if (!slugHint.isBlank()) {
            sources.add("路径提示来自 front matter");
        }

        // ---- metadata (canonical first for stable YAML, then unknown fields)
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("title", title);
        metadata.put("description", description);
        metadata.put("date", date);
        if (!updated.isBlank()) {
            metadata.put("updated", updated);
        }
        metadata.put("image", image);
        if (cover != null) {
            metadata.put("cover", cover);
        }
        metadata.put("type", type);
        metadata.put("categories", new ArrayList<>(categories));
        metadata.put("tags", new ArrayList<>(tags));
        metadata.put("recommend", recommend);
        metadata.put("draft", draftFlag);
        for (Map.Entry<String, Object> entry : frontMatter.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            String lower = key.strip().toLowerCase(Locale.ROOT);
            if (RECOGNIZED_KEYS.contains(lower)) {
                continue;
            }
            metadata.putIfAbsent(key, entry.getValue());
        }

        if (body.isEmpty()) {
            warnings.add("正文为空");
        }

        return new ParsedDocument(format, metadata, body, slugHint, draftFlag,
                new ArrayList<>(sources), new ArrayList<>(warnings));
    }

    private ParsedDocument fallbackDocument(String format, String fileName, String text, List<String> warnings) {
        List<String> sources = new ArrayList<>();
        String title = titleFromFileName(baseName(fileName));
        if (title.isBlank()) {
            title = "未命名文章";
        } else {
            sources.add("标题来自文件名");
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("title", title);
        metadata.put("description", "");
        metadata.put("date", "");
        metadata.put("image", "");
        metadata.put("type", "tech");
        metadata.put("categories", new ArrayList<String>());
        metadata.put("tags", new ArrayList<String>());
        metadata.put("recommend", 0);
        metadata.put("draft", false);
        String body = trimBlankEdges(normalizeText(text));
        if (body.isEmpty()) {
            warnings.add("正文为空");
        }
        return new ParsedDocument(format, metadata, body, "", false, sources, new ArrayList<>(warnings));
    }

    // ------------------------------------------------------------------ HTML / TXT extraction

    private record HtmlResult(String title, String titleSource, String description, String body, boolean converted) {
    }

    private record TextResult(String title, String body) {
    }

    private HtmlResult extractHtml(String raw) {
        String html = raw == null ? "" : raw;
        Document doc = Jsoup.parse(html);

        String title = collapseWhitespace(doc.title());
        String titleSource = title.isBlank() ? "" : "标题来自 HTML <title>";

        String description = "";
        for (Element meta : doc.select("meta")) {
            String name = meta.attr("name").strip().toLowerCase(Locale.ROOT);
            if (name.equals("description")) {
                String content = collapseWhitespace(meta.attr("content"));
                if (!content.isBlank()) {
                    description = content;
                    break;
                }
            }
        }
        if (description.isBlank()) {
            for (Element meta : doc.select("meta")) {
                String property = meta.attr("property").strip().toLowerCase(Locale.ROOT);
                String name = meta.attr("name").strip().toLowerCase(Locale.ROOT);
                if (property.equals("og:description") || name.equals("og:description")) {
                    String content = collapseWhitespace(meta.attr("content"));
                    if (!content.isBlank()) {
                        description = content;
                        break;
                    }
                }
            }
        }

        Element root = doc.selectFirst("article");
        if (root == null) {
            root = doc.selectFirst("main");
        }
        if (root == null) {
            root = doc.body();
        }
        if (root == null) {
            return new HtmlResult(title, titleSource, description, "", true);
        }
        root.select("script, style, noscript, template, iframe, nav, footer").remove();

        if (title.isBlank()) {
            Element h1 = root.selectFirst("h1");
            if (h1 == null) {
                h1 = doc.selectFirst("h1");
            }
            if (h1 != null && !h1.text().isBlank()) {
                title = collapseWhitespace(h1.text());
                titleSource = "标题来自 HTML <h1>";
            }
        }

        // Protect <img> tags ourselves: flexmark's html2md turns short names like "x.png" into
        // emoji shortcuts (:x:) and drops alt/title. Convert them to placeholders first.
        List<String> imageMarkdown = new ArrayList<>();
        for (Element img : root.select("img")) {
            String src = img.attr("src").strip();
            if (src.isEmpty()) {
                img.remove();
                continue;
            }
            String alt = img.attr("alt");
            String imgTitle = img.attr("title");
            String token = "IMPORTPARSERIMG" + imageMarkdown.size() + "TOKEN";
            imageMarkdown.add(buildImageMarkdown(alt, src, imgTitle));
            img.replaceWith(new TextNode(token));
        }

        String markdown;
        try {
            MutableDataSet options = new MutableDataSet();
            options.set(FlexmarkHtmlConverter.SETEXT_HEADINGS, false);
            markdown = FlexmarkHtmlConverter.builder(options).build().convert(root.html());
            if (markdown == null) {
                markdown = "";
            }
            for (int i = 0; i < imageMarkdown.size(); i++) {
                markdown = markdown.replace("IMPORTPARSERIMG" + i + "TOKEN", imageMarkdown.get(i));
            }
        } catch (RuntimeException e) {
            markdown = root.text();
        }
        return new HtmlResult(title, titleSource, description, normalizeText(markdown), true);
    }

    private static String buildImageMarkdown(String alt, String src, String title) {
        String safeAlt = alt == null ? "" : alt.replace("\r", " ").replace("\n", " ").replace("]", "\\]");
        String destination = needsAngleBrackets(src) ? "<" + src + ">" : src;
        StringBuilder sb = new StringBuilder("![").append(safeAlt).append("](").append(destination);
        if (title != null && !title.isBlank()) {
            sb.append(" \"").append(title.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"");
        }
        return sb.append(")").toString();
    }

    private TextResult extractText(String text) {
        String[] lines = text.split("\n", -1);
        int idx = -1;
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].isBlank()) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return new TextResult("", "");
        }
        String title = lines[idx].strip();
        if (title.startsWith("#")) {
            title = title.replaceFirst("^#+\\s*", "").strip();
        }
        StringBuilder body = new StringBuilder();
        for (int i = idx + 1; i < lines.length; i++) {
            if (body.length() > 0 || !lines[i].isBlank()) {
                if (body.length() > 0) {
                    body.append('\n');
                }
                body.append(lines[i]);
            }
        }
        return new TextResult(title, body.toString());
    }

    // ------------------------------------------------------------------ metadata helpers

    private static Object firstPresent(Map<String, Object> ci, String... keys) {
        for (String key : keys) {
            if (!ci.containsKey(key)) {
                continue;
            }
            Object value = ci.get(key);
            if (value == null) {
                continue;
            }
            if (value instanceof CharSequence cs && cs.toString().isBlank()) {
                continue;
            }
            if (value instanceof Collection<?> c && c.isEmpty()) {
                continue;
            }
            if (value instanceof Map<?, ?> m && m.isEmpty()) {
                continue;
            }
            return value;
        }
        return null;
    }

    private static Object firstDateValue(Map<String, Object> ci) {
        for (String key : DATE_KEYS) {
            if (!ci.containsKey(key)) {
                continue;
            }
            Object value = ci.get(key);
            if (value == null || value instanceof Boolean) {
                continue;
            }
            if (value instanceof CharSequence cs && cs.toString().isBlank()) {
                continue;
            }
            return value;
        }
        return null;
    }

    private static Map<String, Object> caseInsensitive(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            out.putIfAbsent(entry.getKey().strip().toLowerCase(Locale.ROOT), entry.getValue());
        }
        return out;
    }

    private static Map<String, Object> caseInsensitiveMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            out.putIfAbsent(entry.getKey().toString().strip().toLowerCase(Locale.ROOT), entry.getValue());
        }
        return out;
    }

    private static String scalarText(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof CharSequence cs) {
            return cs.toString().strip();
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        if (value instanceof java.util.Date date) {
            return OUT_DATE.format(LocalDateTime.ofInstant(date.toInstant(), TimeUtils.ZONE));
        }
        return "";
    }

    private static String displayValue(Object value) {
        String s = value == null ? "" : String.valueOf(value).strip();
        return truncateChars(s, 60);
    }

    private static String imageValue(Object raw) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof Map<?, ?> map) {
            return extractImageFromMap(caseInsensitiveMap(map));
        }
        if (raw instanceof Collection<?> collection) {
            for (Object item : collection) {
                String s = imageValue(item);
                if (!s.isEmpty()) {
                    return s;
                }
            }
            return "";
        }
        return scalarText(raw).strip();
    }

    private static String extractImageFromMap(Map<String, Object> map) {
        if (map == null) {
            return "";
        }
        for (String key : new String[]{"image", "src", "url"}) {
            String s = imageValue(map.get(key));
            if (!s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    private static Map<String, Object> buildCover(Map<String, Object> coverMap, String title, String description) {
        String ct = scalarText(coverMap.get("title")).strip();
        if (ct.isEmpty()) {
            ct = title == null ? "" : title;
        }
        ct = truncateChars(ct, 80);

        String cs = scalarText(coverMap.get("subtitle")).strip();
        if (cs.isEmpty()) {
            String base = description == null || description.isBlank()
                    ? (title == null ? "" : title) : description;
            cs = truncateChars(base.strip(), 40);
        } else {
            cs = truncateChars(cs, 160);
        }

        String ci = scalarText(coverMap.get("icon")).strip();
        if (ci.isEmpty()) {
            ci = "ph:leaf-fill";
        }
        ci = truncateChars(ci, 80);

        int focus = 50;
        Object rawFocus = coverMap.get("focus");
        if (rawFocus instanceof Number n) {
            focus = n.intValue();
        } else if (rawFocus != null) {
            String fs = scalarText(rawFocus);
            if (!fs.isEmpty()) {
                try {
                    focus = Integer.parseInt(fs);
                } catch (NumberFormatException ignored) {
                    try {
                        focus = (int) Math.round(Double.parseDouble(fs));
                    } catch (NumberFormatException ignored2) {
                        focus = 50;
                    }
                }
            }
        }
        focus = clampInt(focus, 0, 100);

        Map<String, Object> cover = new LinkedHashMap<>();
        cover.put("title", ct);
        cover.put("subtitle", cs);
        cover.put("icon", ci);
        cover.put("focus", focus);
        return cover;
    }

    private static int normalizeRecommend(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (value instanceof Number n) {
            return clampInt(n.intValue(), 0, 99);
        }
        String s = scalarText(value);
        if (s.isEmpty()) {
            return 0;
        }
        if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("yes")) {
            return 1;
        }
        if (s.equalsIgnoreCase("false") || s.equalsIgnoreCase("no")) {
            return 0;
        }
        try {
            return clampInt(Integer.parseInt(s), 0, 99);
        } catch (NumberFormatException ignored) {
            // fall through
        }
        try {
            return clampInt((int) Math.round(Double.parseDouble(s)), 0, 99);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static List<String> cleanTerms(Object value, int maxItems, int maxLen) {
        if (value == null || value instanceof Map<?, ?>) {
            return new ArrayList<>();
        }
        List<String> pieces = new ArrayList<>();
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                if (item == null || item instanceof Map<?, ?>) {
                    continue;
                }
                if (item instanceof Collection<?> nested) {
                    for (Object n : nested) {
                        if (n != null && !(n instanceof Map<?, ?>)) {
                            pieces.add(scalarText(n));
                        }
                    }
                } else {
                    pieces.add(scalarText(item));
                }
            }
        } else {
            String s = scalarText(value);
            if (s.isEmpty()) {
                return new ArrayList<>();
            }
            for (String part : s.split("[,，、/]")) {
                pieces.add(part);
            }
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String piece : pieces) {
            String t = piece == null ? "" : piece.strip();
            if (t.isEmpty()) {
                continue;
            }
            t = truncateChars(t, maxLen);
            if (t.isEmpty()) {
                continue;
            }
            out.add(t);
            if (out.size() >= maxItems) {
                break;
            }
        }
        return new ArrayList<>(out);
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        String s = scalarText(value).strip().toLowerCase(Locale.ROOT);
        return s.equals("true") || s.equals("yes") || s.equals("y") || s.equals("1") || s.equals("on");
    }

    private static boolean isExplicitFalse(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return !b;
        }
        if (value instanceof Number n) {
            return n.intValue() == 0;
        }
        String s = scalarText(value).strip().toLowerCase(Locale.ROOT);
        return s.equals("false") || s.equals("no") || s.equals("n") || s.equals("0") || s.equals("off");
    }

    private static String normalizeSlugHint(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        int q = s.indexOf('?');
        int h = s.indexOf('#');
        int cut = -1;
        if (q >= 0) {
            cut = q;
        }
        if (h >= 0 && (cut < 0 || h < cut)) {
            cut = h;
        }
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            int slash = s.indexOf('/', scheme + 3);
            s = slash >= 0 ? s.substring(slash) : "";
        }
        s = s.replace('\\', '/').strip();
        boolean changed = true;
        while (changed) {
            changed = false;
            while (s.startsWith("/")) {
                s = s.substring(1);
                changed = true;
            }
            String lower = s.toLowerCase(Locale.ROOT);
            for (String prefix : new String[]{"src/content/posts/", "content/posts/", "content/novel/",
                    "posts/", "_posts/"}) {
                if (lower.startsWith(prefix)) {
                    s = s.substring(prefix.length());
                    changed = true;
                    break;
                }
            }
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) {
            s = s.substring(0, s.length() - 5);
        } else if (lower.endsWith(".htm")) {
            s = s.substring(0, s.length() - 4);
        } else if (lower.endsWith(".md")) {
            s = s.substring(0, s.length() - 3);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.strip();
    }

    // ------------------------------------------------------------------ dates

    private static DateTimeFormatter strict(String pattern) {
        return DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT);
    }

    private static DateTimeFormatter matchDateTime(String s) {
        for (DateTimeFormatter f : DATE_TIME_FORMATS) {
            try {
                LocalDateTime.parse(s, f);
                return f;
            } catch (DateTimeParseException ignored) {
                // try next
            }
        }
        return null;
    }

    private static String formatDateString(String raw) {
        String s = raw.strip();
        if (s.isEmpty()) {
            return null;
        }
        if (s.endsWith("z")) {
            s = s.substring(0, s.length() - 1) + "Z";
        }
        // ISO offset / Z (2026-03-04T08:30:00+08:00)
        try {
            OffsetDateTime odt = OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            return OUT_DATE.format(odt.atZoneSameInstant(TimeUtils.ZONE).toLocalDateTime());
        } catch (DateTimeParseException ignored) {
            // try next
        }
        for (DateTimeFormatter f : OFFSET_FORMATS) {
            try {
                OffsetDateTime odt = OffsetDateTime.parse(s, f);
                return OUT_DATE.format(odt.atZoneSameInstant(TimeUtils.ZONE).toLocalDateTime());
            } catch (DateTimeParseException ignored) {
                // try next
            }
        }
        try {
            ZonedDateTime zdt = ZonedDateTime.parse(s, DateTimeFormatter.ISO_ZONED_DATE_TIME);
            return OUT_DATE.format(zdt.withZoneSameInstant(TimeUtils.ZONE).toLocalDateTime());
        } catch (DateTimeParseException ignored) {
            // try next
        }
        try {
            return OUT_DATE.format(Instant.parse(s).atZone(TimeUtils.ZONE).toLocalDateTime());
        } catch (DateTimeParseException ignored) {
            // try next
        }
        try {
            return OUT_DATE.format(LocalDateTime.parse(s, DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        } catch (DateTimeParseException ignored) {
            // try next
        }
        for (DateTimeFormatter f : DATE_TIME_FORMATS) {
            try {
                return OUT_DATE.format(LocalDateTime.parse(s, f));
            } catch (DateTimeParseException ignored) {
                // try next
            }
        }
        for (DateTimeFormatter f : DATE_ONLY_FORMATS) {
            try {
                return OUT_DATE.format(LocalDate.parse(s, f).atStartOfDay());
            } catch (DateTimeParseException ignored) {
                // try next
            }
        }
        return null;
    }

    private static String formatDateValue(Object raw) {
        if (raw == null || raw instanceof Boolean) {
            return null;
        }
        if (raw instanceof java.sql.Timestamp ts) {
            return OUT_DATE.format(ts.toLocalDateTime());
        }
        if (raw instanceof java.sql.Date sd) {
            return OUT_DATE.format(sd.toLocalDate().atStartOfDay());
        }
        if (raw instanceof java.util.Date d) {
            return OUT_DATE.format(LocalDateTime.ofInstant(d.toInstant(), TimeUtils.ZONE));
        }
        if (raw instanceof LocalDateTime ldt) {
            return OUT_DATE.format(ldt);
        }
        if (raw instanceof LocalDate ld) {
            return OUT_DATE.format(ld.atStartOfDay());
        }
        if (raw instanceof ZonedDateTime zdt) {
            return OUT_DATE.format(zdt.withZoneSameInstant(TimeUtils.ZONE).toLocalDateTime());
        }
        if (raw instanceof OffsetDateTime odt) {
            return OUT_DATE.format(odt.atZoneSameInstant(TimeUtils.ZONE).toLocalDateTime());
        }
        if (raw instanceof Instant instant) {
            return OUT_DATE.format(LocalDateTime.ofInstant(instant, TimeUtils.ZONE));
        }
        if (raw instanceof java.util.Calendar cal) {
            return OUT_DATE.format(LocalDateTime.ofInstant(cal.toInstant(), TimeUtils.ZONE));
        }
        if (raw instanceof Number n) {
            long v = n.longValue();
            if (v >= 10_000_000L && v <= 99_999_999L) {
                return formatDateString(String.valueOf(v));
            }
            if (v >= 1_000_000_000L && v <= 9_999_999_999L) {
                return OUT_DATE.format(LocalDateTime.ofInstant(Instant.ofEpochSecond(v), TimeUtils.ZONE));
            }
            if (v >= 1_000_000_000_000L && v <= 9_999_999_999_999L) {
                return OUT_DATE.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(v), TimeUtils.ZONE));
            }
            return null;
        }
        if (raw instanceof CharSequence cs) {
            return formatDateString(cs.toString());
        }
        return null;
    }

    private static String dateFromFileName(String fileName) {
        String base = baseName(fileName);
        if (base.isEmpty()) {
            return null;
        }
        Matcher sep = FILE_DATE_SEP.matcher(base);
        int y;
        int m;
        int d;
        if (sep.find()) {
            y = Integer.parseInt(sep.group(1));
            m = Integer.parseInt(sep.group(2));
            d = Integer.parseInt(sep.group(3));
        } else {
            Matcher compact = FILE_DATE_COMPACT.matcher(base);
            if (!compact.find()) {
                return null;
            }
            y = Integer.parseInt(compact.group(1));
            m = Integer.parseInt(compact.group(2));
            d = Integer.parseInt(compact.group(3));
        }
        try {
            return OUT_DATE.format(LocalDate.of(y, m, d).atStartOfDay());
        } catch (DateTimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ title helpers

    private static String firstH1(String body) {
        String[] lines = body.split("\n", -1);
        boolean[] fences = fenceMask(lines);
        for (int i = 0; i < lines.length; i++) {
            if (fences[i]) {
                continue;
            }
            Matcher m = H1_LINE.matcher(lines[i]);
            if (m.matches()) {
                String text = cleanHeadingText(m.group(1));
                if (!text.isBlank()) {
                    return text;
                }
            }
        }
        return null;
    }

    private static String cleanHeadingText(String raw) {
        String s = raw == null ? "" : raw.strip();
        s = s.replaceFirst("[ \\t]+#+[ \\t]*$", "").strip();
        s = MD_IMAGE_INLINE.matcher(s).replaceAll("$1");
        s = MD_LINK_INLINE.matcher(s).replaceAll("$1");
        s = s.replaceAll("!\\[\\[[^\\]]*\\]\\]", "");
        s = s.replaceAll("\\[\\[([^\\]|]+)(?:\\|([^\\]]+))?\\]\\]", "$2");
        s = s.replaceAll("<[^>]+>", "");
        s = s.replaceAll("[*_~`]+", "");
        return collapseWhitespace(s);
    }

    private static boolean titlesMatch(String a, String b) {
        String na = normalizeTitle(a);
        String nb = normalizeTitle(b);
        return !na.isEmpty() && na.equals(nb);
    }

    private static String normalizeTitle(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        int start = 0;
        int end = t.length();
        while (start < end && isTitleTrimChar(t.codePointAt(start))) {
            start += Character.charCount(t.codePointAt(start));
        }
        while (end > start && isTitleTrimChar(t.codePointBefore(end))) {
            end -= Character.charCount(t.codePointBefore(end));
        }
        return t.substring(start, end);
    }

    private static boolean isTitleTrimChar(int cp) {
        int type = Character.getType(cp);
        return type == Character.CONNECTOR_PUNCTUATION || type == Character.DASH_PUNCTUATION
                || type == Character.START_PUNCTUATION || type == Character.END_PUNCTUATION
                || type == Character.INITIAL_QUOTE_PUNCTUATION || type == Character.FINAL_QUOTE_PUNCTUATION
                || type == Character.OTHER_PUNCTUATION || type == Character.MATH_SYMBOL
                || type == Character.CURRENCY_SYMBOL || type == Character.MODIFIER_SYMBOL
                || type == Character.OTHER_SYMBOL;
    }

    private record StripResult(boolean removed, String body) {
    }

    private static StripResult stripLeadingTitleH1(String body, String title, boolean titleFromH1) {
        String[] lines = body.split("\n", -1);
        boolean[] fences = fenceMask(lines);
        int i = 0;
        while (i < lines.length && lines[i].isBlank()) {
            i++;
        }
        if (i >= lines.length || fences[i]) {
            return new StripResult(false, body);
        }
        Matcher m = H1_LINE.matcher(lines[i]);
        if (!m.matches()) {
            return new StripResult(false, body);
        }
        String h1 = cleanHeadingText(m.group(1));
        if (!(titleFromH1 || titlesMatch(h1, title))) {
            return new StripResult(false, body);
        }
        int j = i + 1;
        while (j < lines.length && lines[j].isBlank()) {
            j++;
        }
        List<String> out = new ArrayList<>(lines.length);
        for (int k = 0; k < i; k++) {
            out.add(lines[k]);
        }
        for (int k = j; k < lines.length; k++) {
            out.add(lines[k]);
        }
        return new StripResult(true, String.join("\n", out));
    }

    private static String titleFromFileName(String fileName) {
        String base = baseName(fileName);
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        base = stripDatePrefix(base);
        base = base.replace('-', ' ').replace('_', ' ');
        return collapseWhitespace(base);
    }

    private static String stripDatePrefix(String value) {
        String s = value == null ? "" : value;
        Matcher sep = DATE_PREFIX_SEP.matcher(s);
        if (sep.find()) {
            return s.substring(sep.end()).strip();
        }
        Matcher compact = DATE_PREFIX_COMPACT.matcher(s);
        if (compact.find()) {
            return s.substring(compact.end()).strip();
        }
        return s.strip();
    }

    // ------------------------------------------------------------------ body transforms

    private static String convertObsidian(String chunk, boolean[] changed) {
        if (chunk == null || chunk.isEmpty()) {
            return chunk;
        }
        String original = chunk;
        String s = OBS_COMMENT.matcher(chunk).replaceAll("");
        s = OBS_EMBED.matcher(s).replaceAll(mr -> {
            String content = mr.group(1);
            int pipe = content.indexOf('|');
            String target = (pipe >= 0 ? content.substring(0, pipe) : content).strip();
            String alt = pipe >= 0 ? content.substring(pipe + 1).strip() : target;
            if (target.isEmpty()) {
                return Matcher.quoteReplacement(mr.group(0));
            }
            if (alt.isEmpty()) {
                alt = target;
            }
            String dest = needsAngleBrackets(target) ? "<" + target + ">" : target;
            return Matcher.quoteReplacement("![" + alt.replace("]", "\\]") + "](" + dest + ")");
        });
        s = OBS_LINK.matcher(s).replaceAll(mr -> {
            String content = mr.group(1);
            int pipe = content.indexOf('|');
            String target = (pipe >= 0 ? content.substring(0, pipe) : content).strip();
            String alias = pipe >= 0 ? content.substring(pipe + 1).strip() : "";
            String display = alias.isEmpty() ? target : alias;
            if (display.startsWith("#")) {
                display = display.substring(1);
            } else if (alias.isEmpty() && display.contains("#")) {
                display = display.substring(0, display.indexOf('#')).strip();
            }
            return Matcher.quoteReplacement(display.isEmpty() ? mr.group(0) : display);
        });
        if (!s.equals(original)) {
            changed[0] = true;
        }
        return s;
    }

    private static String convertHexo(String chunk, boolean[] hexoLeft) {
        if (chunk == null || chunk.isEmpty()) {
            return chunk;
        }
        String s = HEXO_ASSET_IMG.matcher(chunk).replaceAll(mr -> {
            String path = mr.group(1).strip();
            String alt = mr.group(2) == null ? "" : mr.group(2).strip();
            String dest = needsAngleBrackets(path) ? "<" + path + ">" : path;
            return Matcher.quoteReplacement("![" + alt.replace("]", "\\]") + "](" + dest + ")");
        });
        s = HEXO_ASSET_PATH.matcher(s).replaceAll(mr -> Matcher.quoteReplacement(mr.group(1).strip()));
        if (HEXO_ANY.matcher(s).find()) {
            hexoLeft[0] = true;
        }
        return s;
    }

    // ------------------------------------------------------------------ extractDescription

    /**
     * Extracts a one-line plain-text summary from the first paragraph of a Markdown body.
     * Code blocks, images, links, headings, tables syntax and emphasis are removed; a Hexo
     * {@code <!-- more -->} marker makes the text before it the preferred source.
     * The result never exceeds {@code maxLength} characters (the ellipsis counts).
     */
    public String extractDescription(String body, int maxLength) {
        if (body == null || body.isBlank() || maxLength <= 0) {
            return "";
        }
        try {
            String text = normalizeText(body);
            int more = findOutsideCode(text, MORE_MARKER);
            if (more >= 0) {
                String before = text.substring(0, more);
                if (!before.isBlank()) {
                    text = before;
                }
            }
            text = removeFencedBlocks(text);
            text = HTML_COMMENT.matcher(text).replaceAll(" ");
            text = OBS_COMMENT.matcher(text).replaceAll(" ");
            text = text.replaceAll("(?is)<(script|style|pre|code)\\b[^>]*>.*?</\\1>", " ");
            text = text.replaceAll("(?s)!\\[\\[[^\\]]*\\]\\]", " ");
            text = text.replaceAll("(?i)<img\\b[^>]*>", " ");

            String[] lines = text.split("\n", -1);
            StringBuilder block = new StringBuilder();
            String result = "";
            for (String line : lines) {
                String stripped = line.strip();
                boolean blockBoundary = isHeadingLine(line) || isHorizontalRule(stripped)
                        || isReferenceDefinition(stripped) || isTableSeparator(stripped);
                if (stripped.isEmpty() || blockBoundary) {
                    if (block.length() > 0) {
                        String cleaned = cleanSummaryBlock(block.toString());
                        if (!cleaned.isEmpty()) {
                            result = cleaned;
                            break;
                        }
                        block.setLength(0);
                    }
                    continue;
                }
                if (block.length() > 0) {
                    block.append('\n');
                }
                block.append(line);
            }
            if (result.isEmpty() && block.length() > 0) {
                result = cleanSummaryBlock(block.toString());
            }
            if (result.isEmpty()) {
                return "";
            }
            if (result.length() > maxLength) {
                if (maxLength == 1) {
                    return "…";
                }
                int cut = maxLength - 1;
                if (cut > 0 && Character.isHighSurrogate(result.charAt(cut - 1))) {
                    cut--;
                }
                result = result.substring(0, cut).stripTrailing() + "…";
            }
            return result;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String cleanSummaryBlock(String block) {
        String s = block;
        s = INLINE_CODE.matcher(s).replaceAll(" ");
        s = s.replaceAll("(?s)!\\[\\[[^\\]]*\\]\\]", " ");
        s = MD_IMAGE_INLINE.matcher(s).replaceAll(" ");
        s = MD_IMAGE_REF.matcher(s).replaceAll(" ");
        s = s.replaceAll("(?is)<img\\b[^>]*>", " ");
        s = s.replaceAll("(?i)<br\\s*/?>", " ");
        s = s.replaceAll("(?i)</?(?:p|div|li|ul|ol|tr|td|th|table|blockquote|h[1-6])\\b[^>]*>", " ");
        s = s.replaceAll("<[^>]+>", "");
        s = s.replaceAll("\\[\\[([^\\]|]+)(?:\\|([^\\]]+))?\\]\\]", "$2");
        s = s.replaceAll("!?\\[([^\\]]*)\\]\\([^)]*\\)", "$1");
        s = s.replaceAll("!?\\[([^\\]]*)\\]\\[[^\\]]*\\]", "$1");
        s = s.replaceAll("\\[\\^[^\\]]*\\]", " ");
        s = s.replaceAll("(?i)<https?://[^>]+>", " ");
        s = HEXO_ANY.matcher(s).replaceAll(" ");
        s = s.replaceAll("\\\\([\\\\`*_{}\\[\\]()#+\\-.!>])", "$1");
        s = s.replaceAll("(?s)(\\*\\*|__|~~)(.+?)\\1", "$2");
        s = s.replaceAll("\\*([^*\\n]+)\\*", "$1");
        s = s.replaceAll("(?<![\\p{L}\\p{N}])_([^_\\n]+)_(?![\\p{L}\\p{N}])", "$1");
        s = s.replaceAll("(?m)^[ \\t]{0,3}>[ \\t]?", " ");
        s = s.replaceAll("(?m)^[ \\t]{0,3}(?:[-*+]|\\d+[.)])[ \\t]+(?:\\[[ xX]\\][ \\t]+)?", " ");
        s = s.replaceAll("(?m)^[ \\t]{0,3}#{1,6}[ \\t]+", " ");
        s = s.replace("`", "");
        s = s.replace("|", " ");
        try {
            s = org.jsoup.parser.Parser.unescapeEntities(s, false);
        } catch (RuntimeException ignored) {
            // keep raw entities
        }
        return collapseWhitespace(s);
    }

    private static boolean isHeadingLine(String line) {
        return line != null && line.matches("^ {0,3}#{1,6}(?:[ \\t]+.*|[ \\t]*)$");
    }

    private static boolean isHorizontalRule(String stripped) {
        return stripped != null && stripped.matches("^ {0,3}([-*_])(?:[ \\t]*\\1){2,}[ \\t]*$");
    }

    private static boolean isReferenceDefinition(String stripped) {
        return stripped != null && stripped.matches("^ {0,3}\\[[^\\]\\n]+\\]:[ \\t]*.*$");
    }

    private static boolean isTableSeparator(String stripped) {
        return stripped != null && stripped.contains("-") && TABLE_SEPARATOR.matcher(stripped).matches();
    }

    private static String removeFencedBlocks(String text) {
        String[] lines = text.split("\n", -1);
        boolean[] fences = fenceMask(lines);
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            if (!fences[i]) {
                sb.append(lines[i]);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ fenced code utilities

    /**
     * Returns whether each line belongs to a fenced code block (including the fence lines).
     */
    private static boolean[] fenceMask(String[] lines) {
        boolean[] mask = new boolean[lines.length];
        char fenceChar = 0;
        int fenceLen = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (fenceLen > 0) {
                mask[i] = true;
                if (isClosingFence(line, fenceChar, fenceLen)) {
                    fenceLen = 0;
                }
                continue;
            }
            int[] open = fenceOpen(line);
            if (open != null) {
                mask[i] = true;
                fenceChar = (char) open[0];
                fenceLen = open[1];
            }
        }
        return mask;
    }

    private static int[] fenceOpen(String line) {
        if (line == null) {
            return null;
        }
        int i = 0;
        int n = line.length();
        while (i < n && i < 3 && line.charAt(i) == ' ') {
            i++;
        }
        char c = i < n ? line.charAt(i) : 0;
        if (c != '`' && c != '~') {
            return null;
        }
        int start = i;
        while (i < n && line.charAt(i) == c) {
            i++;
        }
        int len = i - start;
        if (len < 3) {
            return null;
        }
        if (c == '`' && line.indexOf('`', i) >= 0) {
            return null;
        }
        return new int[]{c, len};
    }

    private static boolean isClosingFence(String line, char fenceChar, int fenceLen) {
        if (line == null) {
            return false;
        }
        int i = 0;
        int n = line.length();
        while (i < n && i < 3 && line.charAt(i) == ' ') {
            i++;
        }
        int start = i;
        while (i < n && line.charAt(i) == fenceChar) {
            i++;
        }
        if (i - start < fenceLen) {
            return false;
        }
        return line.substring(i).isBlank();
    }

    /**
     * Marks fenced code blocks and inline code spans (excluding newlines, which remain
     * unmasked so callers can scan line by line).
     */
    private static boolean[] codeMask(String text) {
        int n = text.length();
        boolean[] mask = new boolean[n];
        String[] lines = text.split("\n", -1);
        boolean[] fences = fenceMask(lines);
        int offset = 0;
        for (int li = 0; li < lines.length; li++) {
            int len = lines[li].length();
            if (fences[li]) {
                for (int k = offset; k < offset + len; k++) {
                    mask[k] = true;
                }
            }
            offset += len + 1;
        }
        int i = 0;
        while (i < n) {
            if (mask[i]) {
                i++;
                continue;
            }
            if (text.charAt(i) == '`' && !isEscaped(text, i)) {
                int run = 1;
                while (i + run < n && text.charAt(i + run) == '`') {
                    run++;
                }
                int close = findBacktickClose(text, i + run, run, mask);
                if (close >= 0) {
                    for (int k = i; k < close + run; k++) {
                        if (text.charAt(k) != '\n') {
                            mask[k] = true;
                        }
                    }
                    i = close + run;
                    continue;
                }
                i += run;
                continue;
            }
            i++;
        }
        return mask;
    }

    private static int findBacktickClose(String text, int from, int runLen, boolean[] mask) {
        int i = from;
        int n = text.length();
        while (i < n) {
            if (mask[i]) {
                return -1;
            }
            if (text.charAt(i) == '`') {
                int run = 1;
                while (i + run < n && text.charAt(i + run) == '`') {
                    run++;
                }
                if (run == runLen) {
                    return i;
                }
                i += run;
                continue;
            }
            i++;
        }
        return -1;
    }

    private static boolean isEscaped(String text, int index) {
        int count = 0;
        for (int i = index - 1; i >= 0 && text.charAt(i) == '\\'; i--) {
            count++;
        }
        return count % 2 == 1;
    }

    private static String transformOutsideCode(String text, Function<String, String> fn) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        boolean[] mask = codeMask(text);
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        int n = text.length();
        while (i < n) {
            if (mask[i]) {
                out.append(text.charAt(i));
                i++;
                continue;
            }
            int start = i;
            while (i < n && !mask[i]) {
                i++;
            }
            out.append(fn.apply(text.substring(start, i)));
        }
        return out.toString();
    }

    private static int findOutsideCode(String text, Pattern pattern) {
        boolean[] mask = codeMask(text);
        int i = 0;
        int n = text.length();
        while (i < n) {
            if (mask[i]) {
                i++;
                continue;
            }
            int start = i;
            while (i < n && !mask[i]) {
                i++;
            }
            Matcher m = pattern.matcher(text.substring(start, i));
            if (m.find()) {
                return start + m.start();
            }
        }
        return -1;
    }

    private static String maskInlineCodeToSpaces(String line) {
        boolean[] mask = codeMask(line);
        char[] chars = line.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (mask[i]) {
                chars[i] = ' ';
            }
        }
        return new String(chars);
    }

    private static List<String> extractObsidianTags(String body, int max) {
        if (body == null || body.isBlank()) {
            return new ArrayList<>();
        }
        String[] lines = body.split("\n", -1);
        boolean[] fences = fenceMask(lines);
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        for (int i = 0; i < lines.length; i++) {
            if (fences[i]) {
                continue;
            }
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            String stripped = line.stripLeading();
            if (stripped.startsWith("#")) {
                int h = 0;
                while (h < stripped.length() && stripped.charAt(h) == '#') {
                    h++;
                }
                if (h >= stripped.length() || stripped.charAt(h) == ' ' || stripped.charAt(h) == '\t') {
                    continue; // heading line
                }
            }
            String scan = maskInlineCodeToSpaces(line);
            scan = scan.replaceAll("(?i)https?://\\S+", " ");
            Matcher m = BODY_TAG.matcher(scan);
            while (m.find()) {
                String tag = m.group(1);
                while (tag.endsWith("-") || tag.endsWith("/")) {
                    tag = tag.substring(0, tag.length() - 1);
                }
                if (tag.isEmpty()) {
                    continue;
                }
                tags.add(truncateChars(tag, 30));
                if (tags.size() >= max) {
                    return new ArrayList<>(tags);
                }
            }
        }
        return new ArrayList<>(tags);
    }

    private static String normalizeText(String raw) {
        if (raw == null) {
            return "";
        }
        String s = stripBom(raw);
        if (s.indexOf('\r') >= 0) {
            s = s.replace("\r\n", "\n").replace('\r', '\n');
        }
        return s;
    }

    private static String stripBom(String s) {
        if (s == null) {
            return "";
        }
        int i = 0;
        while (i < s.length() && s.charAt(i) == '\uFEFF') {
            i++;
        }
        return i == 0 ? s : s.substring(i);
    }

    private static String trimBlankEdges(String body) {
        if (body == null) {
            return "";
        }
        String text = body;
        int start = 0;
        int n = text.length();
        while (start < n) {
            int nl = text.indexOf('\n', start);
            int end = nl < 0 ? n : nl;
            if (text.substring(start, end).isBlank()) {
                if (nl < 0) {
                    return "";
                }
                start = nl + 1;
            } else {
                break;
            }
        }
        String out = text.substring(start);
        int end = out.length();
        while (end > 0 && Character.isWhitespace(out.charAt(end - 1))) {
            end--;
        }
        return out.substring(0, end);
    }

    private static boolean hasMdxSyntax(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        String[] lines = body.split("\n", -1);
        boolean[] fences = fenceMask(lines);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (!fences[i]) {
                sb.append(lines[i]).append('\n');
            }
        }
        String visible = sb.toString();
        return MDX_IMPORT_EXPORT.matcher(visible).find() || MDX_JSX.matcher(visible).find();
    }

    // ------------------------------------------------------------------ suggestId

    public String suggestId(ParsedDocument doc, String relativePath, ImportOptions options) {
        ImportOptions opts = normalizeOptions(options);
        Map<String, Object> metadata = doc != null && doc.metadata() != null ? doc.metadata() : Map.of();
        String title = scalarText(metadata.get("title")).strip();
        String date = scalarText(metadata.get("date")).strip();
        String slugHint = doc != null && doc.slugHint() != null ? doc.slugHint().strip() : "";
        String rel = relativePath == null ? "" : relativePath.replace('\\', '/');

        // ---- leaf
        String leaf = "";
        if (!slugHint.isEmpty()) {
            String hint = slugHint;
            while (hint.endsWith("/")) {
                hint = hint.substring(0, hint.length() - 1);
            }
            int slash = hint.lastIndexOf('/');
            String slugLeaf = slash >= 0 ? hint.substring(slash + 1) : hint;
            if (isGenericName(slugLeaf)) {
                slugLeaf = "";
            }
            leaf = sanitizeLeaf(slugLeaf);
        }
        if (leaf.isEmpty()) {
            String fileName = baseName(rel);
            String stem = stripExtension(fileName);
            stem = stripDatePrefix(stem);
            if (stem.isBlank() || isGenericName(stem)) {
                leaf = titleLeaf(title, date);
            } else {
                leaf = sanitizeLeaf(stem);
                if (leaf.isEmpty()) {
                    leaf = titleLeaf(title, date);
                }
            }
        }
        leaf = limitSegment(leaf);
        if (leaf.isEmpty()) {
            leaf = limitSegment(titleLeaf(title, date));
        }

        // ---- prefix
        List<String> prefix = new ArrayList<>();
        String folder = opts.folderPrefix() == null ? "" : opts.folderPrefix().strip();
        if (!folder.isEmpty()) {
            for (String part : folder.replace('\\', '/').split("/")) {
                String seg = limitSegment(sanitizeLeaf(part));
                if (!seg.isEmpty()) {
                    prefix.add(seg);
                }
            }
        }
        if (prefix.isEmpty()) {
            for (String dir : choosePrefixDirs(directorySegments(rel))) {
                String seg = limitSegment(sanitizeLeaf(dir));
                if (!seg.isEmpty()) {
                    prefix.add(seg);
                }
            }
        }
        if (prefix.isEmpty()) {
            prefix.add(yearOf(date));
        }

        // ---- assemble with length limits (total <= 200, each segment <= 100)
        List<String> segments = new ArrayList<>(prefix);
        segments.add(leaf);
        String joined = String.join("/", segments);
        while (joined.length() > 200 && segments.size() > 1) {
            segments.remove(0);
            joined = String.join("/", segments);
        }
        if (joined.length() > 200) {
            joined = joined.substring(0, 200);
            while (joined.endsWith("/") || joined.endsWith("-") || joined.endsWith(".") || joined.endsWith(" ")) {
                joined = joined.substring(0, joined.length() - 1);
            }
        }
        return joined.isEmpty() ? leaf : joined;
    }

    private static boolean isGenericName(String name) {
        if (name == null) {
            return false;
        }
        String s = name.strip();
        int dot = s.lastIndexOf('.');
        if (dot > 0) {
            s = s.substring(0, dot);
        }
        return GENERIC_NAMES.contains(s.toLowerCase(Locale.ROOT));
    }

    private String titleLeaf(String title, String date) {
        String t = title == null ? "" : title.strip();
        if (t.isEmpty()) {
            t = "未命名文章";
        }
        String slug = slugService.slugify(t);
        if (slug == null) {
            slug = "";
        }
        slug = slug.strip();
        if (slug.isEmpty()) {
            slug = sanitizeLeaf(t);
        } else {
            slug = sanitizeLeaf(slug);
        }
        if (slug.isEmpty()) {
            return fallbackLeaf(date);
        }
        return slug;
    }

    private static String fallbackLeaf(String date) {
        LocalDateTime when = null;
        if (date != null && !date.isBlank()) {
            try {
                when = LocalDateTime.parse(date.strip(), OUT_DATE);
            } catch (DateTimeParseException ignored) {
                // fall through to now
            }
        }
        if (when == null) {
            when = LocalDateTime.now(TimeUtils.ZONE);
        }
        return "post-" + when.format(POST_STAMP);
    }

    private static String yearOf(String date) {
        if (date != null && date.length() >= 4) {
            String y = date.substring(0, 4);
            if (y.chars().allMatch(Character::isDigit)) {
                return y;
            }
        }
        return String.valueOf(LocalDate.now(TimeUtils.ZONE).getYear());
    }

    private static List<String> directorySegments(String rel) {
        String p = rel == null ? "" : rel.replace('\\', '/').strip();
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        if (p.isEmpty()) {
            return new ArrayList<>();
        }
        String[] parts = p.split("/");
        List<String> dirs = new ArrayList<>();
        for (int i = 0; i < parts.length - 1; i++) {
            String seg = parts[i].strip();
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            dirs.add(seg);
        }
        return dirs;
    }

    private static final List<List<String>> MULTI_DIR_MARKERS = List.of(
            List.of("src", "content", "posts"),
            List.of("src", "content", "novel"),
            List.of("src", "content"),
            List.of("source", "_posts"),
            List.of("source", "_drafts"),
            List.of("content", "posts"),
            List.of("content", "novel"),
            List.of("content", "_posts"),
            List.of("content", "_drafts"),
            List.of("src", "posts"),
            List.of("src", "_posts"),
            List.of("src", "_drafts")
    );

    private static final List<String> SINGLE_DIR_MARKERS = List.of("_posts", "_drafts", "content", "posts");

    private static final Set<String> ROOT_DIRS = Set.of("content", "posts", "blog", "docs", "src", "source",
            "_posts", "_drafts", "public");

    /**
     * Directory-prefix rules for ZIP imports: if a structural marker (content/posts, _posts,
     * source/_posts, src/content/posts, ...) occurs anywhere in the directory path, only the
     * segments after it are kept (dropping wrapper roots like "blog"). Otherwise leading
     * common root directories are stripped. The remaining segments form the ID prefix.
     */
    private static List<String> choosePrefixDirs(List<String> dirs) {
        if (dirs == null || dirs.isEmpty()) {
            return new ArrayList<>();
        }
        int n = dirs.size();
        // 1. multi-segment structural markers, earliest position wins (longest at same position)
        for (int i = 0; i < n; i++) {
            for (List<String> marker : MULTI_DIR_MARKERS) {
                if (matchesAt(dirs, i, marker)) {
                    return new ArrayList<>(dirs.subList(i + marker.size(), n));
                }
            }
        }
        // 2. single-segment structural markers, earliest position wins
        int best = -1;
        for (int i = 0; i < n; i++) {
            String d = dirs.get(i).toLowerCase(Locale.ROOT);
            if (SINGLE_DIR_MARKERS.contains(d)) {
                best = i;
                break;
            }
        }
        if (best >= 0) {
            return new ArrayList<>(dirs.subList(best + 1, n));
        }
        // 3. strip leading common root directories
        List<String> rest = new ArrayList<>(dirs);
        while (!rest.isEmpty() && ROOT_DIRS.contains(rest.get(0).toLowerCase(Locale.ROOT))) {
            rest.remove(0);
        }
        return rest;
    }

    private static boolean matchesAt(List<String> dirs, int start, List<String> marker) {
        if (start + marker.size() > dirs.size()) {
            return false;
        }
        for (int k = 0; k < marker.size(); k++) {
            if (!dirs.get(start + k).equalsIgnoreCase(marker.get(k))) {
                return false;
            }
        }
        return true;
    }

    private static String stripExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        String s = baseName(fileName);
        int dot = s.lastIndexOf('.');
        if (dot > 0) {
            return s.substring(0, dot);
        }
        return s;
    }

    private static String sanitizeLeaf(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        boolean lastDash = false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\uFEFF' || cp == '\u200B' || cp == '\u200C' || cp == '\u200D') {
                continue;
            }
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.FORMAT) {
                continue;
            }
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == '/' || cp == '\\' || cp == '-') {
                if (sb.length() > 0 && !lastDash) {
                    sb.append('-');
                    lastDash = true;
                }
                continue;
            }
            if ("<>:\"|?*#%".indexOf(cp) >= 0) {
                continue;
            }
            sb.appendCodePoint(cp);
            lastDash = false;
        }
        String out = sb.toString();
        while (out.startsWith("-") || out.startsWith(".") || out.startsWith("~") || out.startsWith(" ")) {
            out = out.substring(1);
        }
        while (out.endsWith("-") || out.endsWith(".") || out.endsWith("~") || out.endsWith(" ")) {
            out = out.substring(0, out.length() - 1);
        }
        out = out.strip();
        if (out.equals(".") || out.equals("..")) {
            return "";
        }
        return out;
    }

    private static String limitSegment(String segment) {
        if (segment == null) {
            return "";
        }
        if (segment.length() <= 100) {
            return segment;
        }
        String base = truncateCodePoints(segment, 80);
        while (base.endsWith("-") || base.endsWith(".")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "-" + shortHash(segment);
    }

    private static String shortHash(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.format("%08x", value.hashCode());
        }
    }

    // ------------------------------------------------------------------ image references

    private enum RefKind {INLINE, HTML, REFERENCE}

    private record ImgRef(int pos, String url, int urlStart, int urlEnd, boolean angle, RefKind kind,
                          char htmlQuote, String defLabel) {
    }

    private record Replacement(int start, int end, String text) {
    }

    private static boolean[] imageScanMask(String body) {
        boolean[] mask = codeMask(body);
        int n = body.length();
        int i = 0;
        while (i + 3 < n) {
            if (!mask[i] && body.charAt(i) == '<' && body.startsWith("<!--", i)) {
                int end = body.indexOf("-->", i + 4);
                int stop = end < 0 ? n : end + 3;
                for (int k = i; k < stop; k++) {
                    mask[k] = true;
                }
                i = stop;
            } else {
                i++;
            }
        }
        return mask;
    }

    private static List<ImgRef> scanImages(String body) {
        List<ImgRef> refs = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return refs;
        }
        boolean[] mask = imageScanMask(body);
        int n = body.length();

        // reference definitions: [label]: url "title"
        Map<String, ImgRef> defs = new LinkedHashMap<>();
        boolean[] skip = java.util.Arrays.copyOf(mask, n);
        int lineStart = 0;
        while (lineStart <= n) {
            int nl = body.indexOf('\n', lineStart);
            int lineEnd = nl < 0 ? n : nl;
            if (lineStart >= n) {
                break;
            }
            if (!skip[lineStart]) {
                String line = body.substring(lineStart, lineEnd);
                Matcher dm = REF_DEF.matcher(line);
                if (dm.matches()) {
                    String label = normalizeRefLabel(dm.group(1));
                    if (!label.isEmpty() && !defs.containsKey(label)) {
                        int vs;
                        int ve;
                        boolean angle;
                        if (dm.group(2) != null) {
                            vs = lineStart + dm.start(2);
                            ve = lineStart + dm.end(2);
                            angle = true;
                        } else {
                            vs = lineStart + dm.start(3);
                            ve = lineStart + dm.end(3);
                            angle = false;
                        }
                        String url = body.substring(vs, ve).strip();
                        if (!url.isEmpty() && !label.isEmpty()) {
                            defs.put(label, new ImgRef(lineStart, unescapeMarkdownUrl(url), vs, ve, angle,
                                    RefKind.REFERENCE, '\0', label));
                        }
                    }
                    for (int k = lineStart; k < lineEnd; k++) {
                        skip[k] = true;
                    }
                }
            }
            if (nl < 0) {
                break;
            }
            lineStart = nl + 1;
        }

        int i = 0;
        while (i < n) {
            if (skip[i]) {
                i++;
                continue;
            }
            char c = body.charAt(i);
            if (c == '!' && i + 1 < n && body.charAt(i + 1) == '[' && !isEscaped(body, i)) {
                int altEnd = findClosingBracket(body, i + 2, skip);
                if (altEnd < 0) {
                    i++;
                    continue;
                }
                if (altEnd + 1 < n && body.charAt(altEnd + 1) == '(' && !skip[altEnd + 1]) {
                    ImgRef inline = parseInlineImage(body, skip, i, altEnd);
                    if (inline != null) {
                        refs.add(inline);
                        i = altEnd + 1;
                        continue;
                    }
                } else if (altEnd + 1 < n && body.charAt(altEnd + 1) == '[' && !skip[altEnd + 1]) {
                    int labelEnd = findClosingBracket(body, altEnd + 2, skip);
                    if (labelEnd > altEnd) {
                        String embedded = body.substring(altEnd + 2, labelEnd).strip();
                        String rawLabel = embedded.isEmpty() ? body.substring(i + 2, altEnd) : embedded;
                        String label = normalizeRefLabel(rawLabel);
                        ImgRef def = defs.get(label);
                        if (def != null) {
                            refs.add(new ImgRef(i, def.url, def.urlStart, def.urlEnd, def.angle,
                                    RefKind.REFERENCE, '\0', label));
                        }
                        i = labelEnd + 1;
                        continue;
                    }
                }
                i = altEnd + 1;
                continue;
            }
            if (c == '<') {
                if (isImgTagStart(body, i)) {
                    int tagEnd = findHtmlTagEnd(body, i);
                    if (tagEnd > i) {
                        ImgRef imgRef = parseHtmlImage(body, i, tagEnd, skip);
                        if (imgRef != null) {
                            refs.add(imgRef);
                        }
                        i = tagEnd;
                        continue;
                    }
                } else if (i + 1 < n && (Character.isLetter(body.charAt(i + 1)) || body.charAt(i + 1) == '/')) {
                    int tagEnd = findHtmlTagEnd(body, i);
                    if (tagEnd > i) {
                        i = tagEnd;
                        continue;
                    }
                }
            }
            i++;
        }
        refs.sort((a, b) -> Integer.compare(a.pos(), b.pos()));
        return refs;
    }

    private static int findClosingBracket(String s, int from, boolean[] skip) {
        int depth = 1;
        int n = s.length();
        for (int i = from; i < n; i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) {
                i++;
                continue;
            }
            if (i < skip.length && skip[i]) {
                continue;
            }
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static ImgRef parseInlineImage(String body, boolean[] skip, int bang, int altEnd) {
        int n = body.length();
        int p = altEnd + 1;
        if (p >= n || body.charAt(p) != '(' || skip[p]) {
            return null;
        }
        p++;
        while (p < n && Character.isWhitespace(body.charAt(p)) && !skip[p]) {
            p++;
        }
        if (p >= n) {
            return null;
        }
        int urlStart;
        int urlEnd;
        boolean angle = false;
        if (body.charAt(p) == '<' && !skip[p]) {
            angle = true;
            int close = -1;
            for (int k = p + 1; k < n; k++) {
                char ch = body.charAt(k);
                if (ch == '\\' && k + 1 < n) {
                    k++;
                    continue;
                }
                if (ch == '\n') {
                    break;
                }
                if (ch == '>' && !skip[k]) {
                    close = k;
                    break;
                }
            }
            if (close < 0) {
                return null;
            }
            urlStart = p + 1;
            urlEnd = close;
            while (urlStart < urlEnd && Character.isWhitespace(body.charAt(urlStart))) {
                urlStart++;
            }
            while (urlEnd > urlStart && Character.isWhitespace(body.charAt(urlEnd - 1))) {
                urlEnd--;
            }
            p = close + 1;
        } else {
            urlStart = p;
            int depth = 0;
            int k = p;
            while (k < n) {
                char ch = body.charAt(k);
                if (ch == '\\' && k + 1 < n) {
                    k += 2;
                    continue;
                }
                if (ch == '(') {
                    depth++;
                    k++;
                    continue;
                }
                if (ch == ')') {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                    k++;
                    continue;
                }
                if (Character.isWhitespace(ch)) {
                    break;
                }
                k++;
            }
            urlEnd = k;
            p = k;
        }
        if (urlEnd <= urlStart) {
            return null;
        }
        int q = p;
        while (q < n && Character.isWhitespace(body.charAt(q)) && !skip[q]) {
            q++;
        }
        if (q < n && (body.charAt(q) == '"' || body.charAt(q) == '\'' || body.charAt(q) == '(') && !skip[q]) {
            char opener = body.charAt(q);
            char closer = opener == '(' ? ')' : opener;
            int t = q + 1;
            while (t < n) {
                char ch = body.charAt(t);
                if (ch == '\\' && t + 1 < n) {
                    t += 2;
                    continue;
                }
                if (ch == closer) {
                    break;
                }
                t++;
            }
            if (t >= n) {
                return null;
            }
            q = t + 1;
            while (q < n && Character.isWhitespace(body.charAt(q)) && !skip[q]) {
                q++;
            }
        }
        if (q >= n || body.charAt(q) != ')' || skip[q]) {
            return null;
        }
        String url = body.substring(urlStart, urlEnd).strip();
        if (url.isEmpty()) {
            return null;
        }
        return new ImgRef(bang, unescapeMarkdownUrl(url), urlStart, urlEnd, angle, RefKind.INLINE, '\0', null);
    }

    private static boolean isImgTagStart(String body, int i) {
        if (i + 4 > body.length()) {
            return false;
        }
        if (!body.regionMatches(true, i + 1, "img", 0, 3)) {
            return false;
        }
        if (i + 4 == body.length()) {
            return true;
        }
        char next = body.charAt(i + 4);
        return Character.isWhitespace(next) || next == '/' || next == '>';
    }

    private static int findHtmlTagEnd(String body, int start) {
        int n = body.length();
        char quote = 0;
        for (int i = start + 1; i < n; i++) {
            char c = body.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i + 1;
            }
        }
        return -1;
    }

    private static ImgRef parseHtmlImage(String body, int tagStart, int tagEnd, boolean[] skip) {
        String tag = body.substring(tagStart, tagEnd);
        Matcher m = HTML_SRC.matcher(tag);
        if (!m.find()) {
            return null;
        }
        int vs;
        int ve;
        char quote;
        if (m.group(1) != null) {
            vs = tagStart + m.start(1);
            ve = tagStart + m.end(1);
            quote = '"';
        } else if (m.group(2) != null) {
            vs = tagStart + m.start(2);
            ve = tagStart + m.end(2);
            quote = '\'';
        } else {
            vs = tagStart + m.start(3);
            ve = tagStart + m.end(3);
            quote = 0;
        }
        int a = vs;
        int b = ve;
        while (a < b && Character.isWhitespace(body.charAt(a))) {
            a++;
        }
        while (b > a && Character.isWhitespace(body.charAt(b - 1))) {
            b--;
        }
        if (a >= b) {
            return null;
        }
        String raw = body.substring(a, b);
        String url;
        try {
            url = org.jsoup.parser.Parser.unescapeEntities(raw, false);
        } catch (RuntimeException e) {
            url = raw;
        }
        if (url.isBlank()) {
            return null;
        }
        return new ImgRef(tagStart, url, a, b, false, RefKind.HTML, quote, null);
    }

    private static String normalizeRefLabel(String label) {
        if (label == null) {
            return "";
        }
        return label.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String unescapeMarkdownUrl(String url) {
        if (url == null) {
            return "";
        }
        return url.replace("\\(", "(").replace("\\)", ")");
    }

    /**
     * Returns every image reference in the body (inline Markdown, HTML img, reference-style
     * images resolved through definitions, data URIs, remote URLs) as clean URLs without angle
     * brackets or titles, deduplicated in first-appearance order. Fenced code blocks and
     * inline code are ignored.
     */
    public List<String> findImageRefs(String body) {
        List<String> out = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return out;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (ImgRef ref : scanImages(body)) {
            if (ref.url() != null && !ref.url().isBlank()) {
                seen.add(ref.url());
            }
        }
        out.addAll(seen);
        return out;
    }

    /**
     * Rewrites the URL part of every image reference using {@code resolver}. Returning null,
     * a blank string, or the original URL keeps the reference untouched. Alt text, titles,
     * angle brackets, quote style and reference definition structure are preserved. Code
     * blocks and inline code are never touched.
     */
    public String rewriteImageRefs(String body, Function<String, String> resolver) {
        if (body == null || body.isEmpty() || resolver == null) {
            return body == null ? "" : body;
        }
        List<ImgRef> refs = scanImages(body);
        if (refs.isEmpty()) {
            return body;
        }
        List<Replacement> replacements = new ArrayList<>();
        Set<Integer> handledDefinitions = new LinkedHashSet<>();
        for (ImgRef ref : refs) {
            if (ref.url() == null || ref.url().isBlank()) {
                continue;
            }
            if (ref.kind() == RefKind.REFERENCE) {
                if (!handledDefinitions.add(ref.urlStart())) {
                    continue;
                }
            }
            String next;
            try {
                next = resolver.apply(ref.url());
            } catch (RuntimeException e) {
                next = null;
            }
            if (next == null || next.isBlank() || next.strip().equals(ref.url())) {
                continue;
            }
            next = next.strip();
            if (ref.kind() == RefKind.HTML) {
                replacements.add(new Replacement(ref.urlStart(), ref.urlEnd(),
                        htmlAttrReplacement(next, ref.htmlQuote())));
            } else {
                String replacement = next;
                if (ref.angle()) {
                    replacement = replacement.replace(">", "%3E").replace("<", "%3C");
                } else if (needsAngleBrackets(replacement)) {
                    replacement = "<" + replacement.replace(">", "%3E") + ">";
                }
                replacements.add(new Replacement(ref.urlStart(), ref.urlEnd(), replacement));
            }
        }
        if (replacements.isEmpty()) {
            return body;
        }
        replacements.sort((a, b) -> Integer.compare(b.start(), a.start()));
        StringBuilder sb = new StringBuilder(body);
        int lastStart = Integer.MAX_VALUE;
        for (Replacement r : replacements) {
            if (r.end() > lastStart || r.start() < 0 || r.end() > body.length()) {
                continue;
            }
            sb.replace(r.start(), r.end(), r.text());
            lastStart = r.start();
        }
        return sb.toString();
    }

    private static String htmlAttrReplacement(String url, char quote) {
        if (quote == '"') {
            return escapeHtmlAttr(url, '"');
        }
        if (quote == '\'') {
            return escapeHtmlAttr(url, '\'');
        }
        boolean needsQuotes = url.chars().anyMatch(c -> Character.isWhitespace(c) || c == '"' || c == '\''
                || c == '=' || c == '<' || c == '>' || c == '`');
        if (needsQuotes) {
            return "\"" + escapeHtmlAttr(url, '"') + "\"";
        }
        return escapeHtmlAttr(url, '\0');
    }

    private static String escapeHtmlAttr(String value, char quote) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '&') {
                sb.append("&amp;");
            } else if (c == '<') {
                sb.append("&lt;");
            } else if (c == '>') {
                sb.append("&gt;");
            } else if (c == '"' && quote == '"') {
                sb.append("&quot;");
            } else if (c == '\'' && quote == '\'') {
                sb.append("&#39;");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean needsAngleBrackets(String url) {
        if (url == null) {
            return false;
        }
        int depth = 0;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (Character.isWhitespace(c) || c == '<' || c == '>') {
                return true;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth < 0) {
                    return true;
                }
            }
        }
        return depth != 0;
    }

    // ------------------------------------------------------------------ small utilities

    private static ImportOptions normalizeOptions(ImportOptions options) {
        ImportOptions d = ImportOptions.defaults();
        if (options == null) {
            return d;
        }
        return new ImportOptions(
                options.target() == null ? d.target() : options.target(),
                options.conflict() == null ? d.conflict() : options.conflict(),
                options.downloadRemoteImages() == null ? d.downloadRemoteImages() : options.downloadRemoteImages(),
                options.inferMetadata() == null ? d.inferMetadata() : options.inferMetadata(),
                options.extractDescription() == null ? d.extractDescription() : options.extractDescription(),
                options.stripTitleHeading() == null ? d.stripTitleHeading() : options.stripTitleHeading(),
                options.folderPrefix() == null ? d.folderPrefix() : options.folderPrefix());
    }

    private static String formatOf(String ext) {
        if (ext == null) {
            return "markdown";
        }
        return switch (ext.toLowerCase(Locale.ROOT)) {
            case "html", "htm" -> "html";
            case "txt" -> "text";
            default -> "markdown";
        };
    }

    private static String extensionOf(String fileName) {
        String base = baseName(fileName);
        int dot = base.lastIndexOf('.');
        if (dot < 0 || dot == base.length() - 1) {
            return "";
        }
        return base.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String baseName(String path) {
        if (path == null) {
            return "";
        }
        String p = path.replace('\\', '/');
        while (p.endsWith("/") && p.length() > 1) {
            p = p.substring(0, p.length() - 1);
        }
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    private static String collapseWhitespace(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        boolean pendingSpace = false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                pendingSpace = sb.length() > 0;
            } else {
                if (pendingSpace) {
                    sb.append(' ');
                    pendingSpace = false;
                }
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String truncateChars(String s, int max) {
        if (s == null) {
            return "";
        }
        if (max <= 0 || s.isEmpty()) {
            return "";
        }
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        int end = s.offsetByCodePoints(0, max);
        return s.substring(0, end);
    }

    private static String truncateCodePoints(String s, int max) {
        if (s == null || s.isEmpty() || max <= 0) {
            return "";
        }
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    private static void addWarning(List<String> warnings, String message) {
        if (warnings == null || message == null) {
            return;
        }
        try {
            warnings.add(message);
        } catch (UnsupportedOperationException ignored) {
            // caller supplied an immutable list; nothing sensible to do
        }
    }
}
