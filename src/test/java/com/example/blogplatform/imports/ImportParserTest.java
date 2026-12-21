package com.example.blogplatform.imports;

import com.example.blogplatform.content.FrontmatterService;
import com.example.blogplatform.content.MarkdownService;
import com.example.blogplatform.content.SlugService;
import com.example.blogplatform.imports.ImportModels.ImportOptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Pure JUnit tests for {@link ImportParser} (no Spring context). Covers contract section 4.7.
 */
class ImportParserTest {

    private final ImportParser parser = new ImportParser(
            new FrontmatterService(), new SlugService(), new MarkdownService());

    private static final ImportOptions DEFAULTS = ImportOptions.defaults();

    private static ImportOptions options(String folderPrefix) {
        return new ImportOptions("draft", "rename", false, true, true, true, folderPrefix == null ? "" : folderPrefix);
    }

    private ImportParser.ParsedDocument doc(String title, String date) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("title", title);
        meta.put("description", "");
        meta.put("date", date);
        meta.put("image", "");
        meta.put("type", "tech");
        meta.put("categories", new ArrayList<String>());
        meta.put("tags", new ArrayList<String>());
        meta.put("recommend", 0);
        meta.put("draft", false);
        return new ImportParser.ParsedDocument("markdown", meta, "", "", false,
                new ArrayList<>(), new ArrayList<>());
    }

    // ------------------------------------------------------------------ decodeText

    @Test
    void decodeTextHandlesUtf8AndBoms() {
        List<String> warnings = new ArrayList<>();
        assertThat(parser.decodeText("你好，世界".getBytes(StandardCharsets.UTF_8), warnings))
                .isEqualTo("你好，世界");
        assertThat(warnings).isEmpty();

        byte[] bom = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'H', 'i'};
        assertThat(parser.decodeText(bom, warnings)).isEqualTo("Hi").doesNotStartWith("\uFEFF");

        byte[] le = concat(new byte[]{(byte) 0xFF, (byte) 0xFE}, "你好".getBytes(StandardCharsets.UTF_16LE));
        assertThat(parser.decodeText(le, warnings)).isEqualTo("你好");

        byte[] be = concat(new byte[]{(byte) 0xFE, (byte) 0xFF}, "世界".getBytes(StandardCharsets.UTF_16BE));
        assertThat(parser.decodeText(be, warnings)).isEqualTo("世界");
    }

    @Test
    void decodeTextFallsBackToGb18030AndThenReplacement() {
        List<String> warnings = new ArrayList<>();
        byte[] gbk = "标题：GBK 编码".getBytes(Charset.forName("GBK"));
        String decoded = parser.decodeText(gbk, warnings);
        assertThat(decoded).isEqualTo("标题：GBK 编码");
        assertThat(warnings).anyMatch(w -> w.contains("GB18030"));

        List<String> badWarnings = new ArrayList<>();
        String replacement = parser.decodeText(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, badWarnings);
        assertThat(replacement).isNotNull();
        assertThat(badWarnings).anyMatch(w -> w.contains("UTF-8") && w.contains("容错"));

        assertThat(parser.decodeText(new byte[0], warnings)).isEmpty();
        assertThat(parser.decodeText(null, warnings)).isEmpty();
        assertThat(parser.decodeText("x".getBytes(StandardCharsets.UTF_8), null)).isEqualTo("x");
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ------------------------------------------------------------------ front matter / aliases

    @Test
    void mapsFrontMatterAliasesCaseInsensitivelyAndConsumesThem() {
        String raw = """
                ---
                Title: 别名标题
                summary: Hexo 摘要
                pubDate: 2026-03-04T08:30:00+08:00
                updated: 2026-03-05 21:10:00
                categories: 代码, 后端
                tags: [Java, 后端, Java]
                featured: true
                coverImage: https://img.example/cover.png
                type: story
                published: false
                permalink: /posts/2025/My-Post.html
                aside: 保留字段
                readingTime: 7
                layout: post
                ---

                正文内容。
                """;
        ImportParser.ParsedDocument doc = parser.parse("note.md", raw, null, DEFAULTS);
        Map<String, Object> meta = doc.metadata();

        assertThat(doc.format()).isEqualTo("markdown");
        assertThat(meta.get("title")).isEqualTo("别名标题");
        assertThat(meta.get("description")).isEqualTo("Hexo 摘要");
        assertThat(meta.get("date")).isEqualTo("2026-03-04 08:30:00");
        assertThat(meta.get("updated")).isEqualTo("2026-03-05 21:10:00");
        assertThat(meta.get("categories")).isEqualTo(List.of("代码", "后端"));
        assertThat(meta.get("tags")).isEqualTo(List.of("Java", "后端"));
        assertThat(meta.get("recommend")).isEqualTo(1);
        assertThat(meta.get("image")).isEqualTo("https://img.example/cover.png");
        assertThat(meta.get("type")).isEqualTo("story");
        assertThat(meta.get("draft")).isEqualTo(true);
        assertThat(doc.draftFlag()).isTrue();
        assertThat(doc.slugHint()).isEqualTo("2025/My-Post");
        assertThat(meta).containsEntry("aside", "保留字段");
        assertThat(meta).doesNotContainKeys("summary", "pubDate", "featured", "coverImage", "published",
                "permalink", "readingTime", "layout", "Title");
        assertThat(doc.body()).isEqualTo("正文内容。");
        assertThat(doc.sources()).anyMatch(s -> s.contains("标题来自 front matter"));
        assertThat(doc.sources()).anyMatch(s -> s.contains("摘要来自 front matter"));
    }

    @Test
    void preservesUnknownFieldsAndDropsReadingTimeAndLayout() {
        String raw = """
                ---
                title: 未知字段
                aside: 保留
                hideInfo: true
                music: song.mp3
                references:
                  - a
                  - b
                readingTime: 3
                layout: post
                ---

                正文。
                """;
        ImportParser.ParsedDocument doc = parser.parse("u.md", raw, null, DEFAULTS);
        Map<String, Object> meta = doc.metadata();
        assertThat(meta).containsEntry("aside", "保留");
        assertThat(meta).containsEntry("hideInfo", true);
        assertThat(meta).containsEntry("music", "song.mp3");
        assertThat(meta).containsKey("references");
        assertThat(meta).doesNotContainKeys("readingTime", "layout");
        assertThat(meta).containsKeys("title", "description", "date", "image", "type", "categories", "tags",
                "recommend", "draft");
        assertThat(meta).doesNotContainKey("updated");
    }

    @Test
    void infersTitleFromH1DateFromFileNameAndDescriptionFromBody() {
        String raw = "# 正文标题\n\n这是 **第一段**，有[链接](https://example.com)和 ![图](a.png)。\n\n第二段不参与摘要。";
        ImportParser.ParsedDocument doc = parser.parse("2025-01-02-my-post.md", raw, null, DEFAULTS);

        assertThat(doc.metadata().get("title")).isEqualTo("正文标题");
        assertThat(doc.metadata().get("date")).isEqualTo("2025-01-02 00:00:00");
        assertThat(doc.body()).doesNotContain("# 正文标题").contains("**第一段**");
        assertThat(doc.sources()).anyMatch(s -> s.contains("标题来自正文 H1"));
        assertThat(doc.sources()).anyMatch(s -> s.contains("日期来自文件名"));
        assertThat(doc.warnings()).anyMatch(w -> w.contains("已移除与标题重复的正文 H1"));
        String description = String.valueOf(doc.metadata().get("description"));
        assertThat(description).contains("第一段").contains("链接").doesNotContain("第二段")
                .doesNotContain("**").doesNotContain("http").doesNotContain("![");
    }

    @Test
    void fallsBackToFileNameForTitleAndLastModifiedForDate() {
        ImportParser.ParsedDocument fromName = parser.parse("2026-05-20_my_first-post.md",
                "只有正文，没有标题。", null, DEFAULTS);
        assertThat(fromName.metadata().get("title")).isEqualTo("my first post");
        assertThat(fromName.metadata().get("date")).isEqualTo("2026-05-20 00:00:00");
        assertThat(fromName.sources()).anyMatch(s -> s.contains("标题来自文件名"));

        ImportParser.ParsedDocument fromTime = parser.parse("note.md", "正文",
                Instant.parse("2025-08-24T01:16:02Z"), DEFAULTS);
        assertThat(fromTime.metadata().get("date")).isEqualTo("2025-08-24 09:16:02");
        assertThat(fromTime.sources()).anyMatch(s -> s.contains("文件修改时间"));

        ImportParser.ParsedDocument noInfer = parser.parse("2026-05-20-post.md", "正文",
                Instant.parse("2025-08-24T01:16:02Z"),
                new ImportOptions("draft", "rename", false, false, true, true, ""));

        assertThat(noInfer.metadata().get("date")).isEqualTo("");
    }

    @Test
    void emptyFileAndUnnamedFileDegradeGracefully() {
        ImportParser.ParsedDocument empty = parser.parse("empty-note.md", "", null, DEFAULTS);
        assertThat(empty.metadata().get("title")).isEqualTo("empty note");
        assertThat(empty.body()).isEmpty();
        assertThat(empty.warnings()).anyMatch(w -> w.contains("正文为空"));

        ImportParser.ParsedDocument anonymous = parser.parse(null, null, null, null);
        assertThat(anonymous.metadata().get("title")).isEqualTo("未命名文章");
        assertThat(anonymous.body()).isEmpty();
        assertThat(anonymous.format()).isEqualTo("markdown");
        assertThat(anonymous.metadata()).containsKeys("title", "description", "date", "image", "type",
                "categories", "tags", "recommend", "draft");
    }

    // ------------------------------------------------------------------ heading cleanup

    @Test
    void stripTitleHeadingOnlyRemovesAMatchingLeadingH1() {
        String matching = "---\ntitle: 标题\n---\n\n# 标题\n\n正文";
        ImportParser.ParsedDocument stripped = parser.parse("a.md", matching, null, DEFAULTS);
        assertThat(stripped.body()).isEqualTo("正文");
        assertThat(stripped.warnings()).anyMatch(w -> w.contains("已移除与标题重复的正文 H1"));

        String casePunct = "---\ntitle: hello world\n---\n\n# Hello World!\n\n正文";
        assertThat(parser.parse("b.md", casePunct, null, DEFAULTS).body()).isEqualTo("正文");

        String different = "---\ntitle: 标题\n---\n\n# 另一个标题\n\n正文";
        assertThat(parser.parse("c.md", different, null, DEFAULTS).body()).contains("# 另一个标题");

        ImportParser.ParsedDocument kept = parser.parse("d.md", matching, null,
                new ImportOptions("draft", "rename", false, true, true, false, ""));
        assertThat(kept.body()).contains("# 标题");

        String later = "---\ntitle: 标题\n---\n\n引言\n\n# 标题\n\n正文";
        assertThat(parser.parse("e.md", later, null, DEFAULTS).body()).contains("# 标题");
    }

    @Test
    void h1InsideCodeFenceIsNotUsedAsTitleOrStripped() {
        String raw = "```\n# 代码里的标题\n```\n\n正文段落。";
        ImportParser.ParsedDocument doc = parser.parse("code-note.md", raw, null, DEFAULTS);
        assertThat(doc.metadata().get("title")).isEqualTo("code note");
        assertThat(doc.body()).contains("# 代码里的标题").contains("```");
    }

    // ------------------------------------------------------------------ description

    @Test
    void extractDescriptionUsesFirstParagraphBeforeMoreMarker() {
        String body = "## 小节\n\n第一段有 **重点** 和 [链接](https://example.com) 与 `行内`。\n\n"
                + "<!-- more -->\n\n第二段不应出现。";
        String desc = parser.extractDescription(body, 160);
        assertThat(desc).startsWith("第一段").contains("重点").contains("链接");
        assertThat(desc).doesNotContain("第二段").doesNotContain("**").doesNotContain("http")
                .doesNotContain("行内").doesNotContain("小节");

        assertThat(parser.extractDescription("第一段内容。\n\n第二段内容。", 160)).isEqualTo("第一段内容。");
        assertThat(parser.extractDescription("```\n代码块\n```\n\n正文段落", 160)).isEqualTo("正文段落");
        assertThat(parser.extractDescription("![图](a.png)\n\n前有[文字](https://x)后有 ![alt](b.png)", 160))
                .isEqualTo("前有文字后有");
        assertThat(parser.extractDescription("  \n\n", 160)).isEmpty();
        assertThat(parser.extractDescription(null, 160)).isEmpty();
    }

    @Test
    void extractDescriptionTruncatesWithEllipsisAtMaxLength() {
        String body = "一二三四五六七八九十".repeat(5);
        String desc = parser.extractDescription(body, 20);
        assertThat(desc).hasSize(20).endsWith("…");
        assertThat(desc.substring(0, 19)).isEqualTo(body.substring(0, 19));

        String shortBody = "短短一句话。";
        assertThat(parser.extractDescription(shortBody, 160)).isEqualTo(shortBody);
    }

    @Test
    void autoDescriptionRespectsExtractDescriptionOption() {
        String raw = "---\ntitle: 摘要开关\n---\n\n第一段正文。";
        ImportParser.ParsedDocument on = parser.parse("a.md", raw, null, DEFAULTS);
        assertThat(on.metadata().get("description")).isEqualTo("第一段正文。");

        ImportParser.ParsedDocument off = parser.parse("a.md", raw, null,
                new ImportOptions("draft", "rename", false, true, false, true, ""));
        assertThat(off.metadata().get("description")).isEqualTo("");
    }

    // ------------------------------------------------------------------ HTML / TXT

    @Test
    void convertsHtmlArticleToMarkdownWithTitleAndDescription() {
        String html = """
                <!doctype html><html><head><title>HTML 文章标题</title>
                <meta name="description" content="来自 HTML 的摘要"></head>
                <body><nav>导航忽略</nav><article><h1>HTML 文章标题</h1>
                <p>这是 <strong>HTML</strong> 正文，包含 <a href="https://example.com">链接</a>。</p>
                <ul><li>第一项</li><li>第二项</li></ul>
                <script>alert('x')</script><footer>页脚忽略</footer></article></body></html>
                """;
        ImportParser.ParsedDocument doc = parser.parse("article.html", html, null, DEFAULTS);
        assertThat(doc.format()).isEqualTo("html");
        assertThat(doc.metadata().get("title")).isEqualTo("HTML 文章标题");
        assertThat(doc.metadata().get("description")).isEqualTo("来自 HTML 的摘要");
        assertThat(doc.body()).contains("**HTML**").contains("链接").contains("第一项")
                .doesNotContain("导航忽略").doesNotContain("页脚忽略").doesNotContain("<script>")
                .doesNotContain("# HTML 文章标题");
        assertThat(doc.warnings()).anyMatch(w -> w.contains("HTML") && w.contains("Markdown"));
        assertThat(doc.sources()).anyMatch(s -> s.contains("标题来自 HTML <title>"));
        assertThat(doc.sources()).anyMatch(s -> s.contains("摘要来自 HTML meta"));
    }

    @Test
    void htmlFallsBackToMainAndH1AndKeepsShortNamedImages() {
        String html = "<html><body><main><h1>Main 标题</h1><p>第一段正文。</p>"
                + "<p>before <img src=\"x.png\" alt=\"图\" title=\"标题\"> after</p></main></body></html>";
        ImportParser.ParsedDocument doc = parser.parse("page.html", html, null, DEFAULTS);
        assertThat(doc.metadata().get("title")).isEqualTo("Main 标题");
        assertThat(doc.metadata().get("description")).isEqualTo("第一段正文。");
        assertThat(doc.body()).doesNotContain("# Main 标题");
        assertThat(doc.body()).contains("![图](x.png \"标题\")");
        assertThat(parser.findImageRefs(doc.body())).containsExactly("x.png");

        String bodyOnly = "<html><body><h1>Body 标题</h1><p>正文内容。</p></body></html>";
        ImportParser.ParsedDocument bodyDoc = parser.parse("b.html", bodyOnly, null, DEFAULTS);
        assertThat(bodyDoc.metadata().get("title")).isEqualTo("Body 标题");
    }

    @Test
    void convertsTxtFirstLineAsTitleAndRestAsBody() {
        String raw = "\n\n# 首行标题\n\n第一段正文。\n\n第二段正文。";
        ImportParser.ParsedDocument doc = parser.parse("plain.txt", raw, null, DEFAULTS);
        assertThat(doc.format()).isEqualTo("text");
        assertThat(doc.metadata().get("title")).isEqualTo("首行标题");
        assertThat(doc.body()).isEqualTo("第一段正文。\n\n第二段正文。");
        assertThat(String.valueOf(doc.metadata().get("description"))).startsWith("第一段正文");

        ImportParser.ParsedDocument onlyTitle = parser.parse("only.txt", "只有标题", null, DEFAULTS);
        assertThat(onlyTitle.metadata().get("title")).isEqualTo("只有标题");
        assertThat(onlyTitle.body()).isEmpty();
        assertThat(onlyTitle.warnings()).anyMatch(w -> w.contains("正文为空"));
    }

    // ------------------------------------------------------------------ Obsidian / Hexo

    @Test
    void convertsObsidianSyntaxOutsideCode() {
        String raw = """
                ---
                title: Obsidian 笔记
                ---

                双链 [[某篇笔记|显示别名]] 和 [[简单笔记]]，图片 ![[cover.png|封面]] 与 ![[plain.png]]。%%隐藏注释%%

                `[[行内代码]]` 和 `![[inline.png]]` 保持原样。

                ```
                ![[inside-code.png]]
                [[NotConverted]]
                %%代码注释%%
                ```

                %%多行
                注释%%
                """;
        ImportParser.ParsedDocument doc = parser.parse("obsidian.md", raw, null, DEFAULTS);
        String body = doc.body();
        assertThat(body).contains("显示别名").contains("简单笔记").contains("![封面](cover.png)")
                .contains("![plain.png](plain.png)").doesNotContain("%%隐藏注释%%").doesNotContain("多行")
                .doesNotContain("[[某篇笔记");
        assertThat(body).contains("`[[行内代码]]`").contains("`![[inline.png]]`");
        assertThat(body).contains("![[inside-code.png]]").contains("[[NotConverted]]").contains("%%代码注释%%");
        assertThat(doc.warnings()).anyMatch(w -> w.contains("已转换 Obsidian 语法"));
    }

    @Test
    void convertsHexoTagsAndRemovesMoreMarkerOnlyOutsideCode() {
        String raw = """
                ---
                title: Hexo 测试
                ---

                这是摘要部分。

                <!-- more -->

                正文开始。

                {% asset_img cover.png "封面配图" %}

                路径：{% asset_path data/file.zip %}

                {% raw %}
                原样保留
                {% endraw %}

                ```
                {% asset_img in-code.png "x" %}
                <!-- more -->
                ```
                """;
        ImportParser.ParsedDocument doc = parser.parse("hexo.md", raw, null, DEFAULTS);
        String body = doc.body();
        assertThat(body).contains("![封面配图](cover.png)")
                .contains("data/file.zip").contains("{% raw %}").contains("{% endraw %}")
                .contains("{% asset_img in-code.png \"x\" %}").contains("原样保留");
        int fenceStart = body.indexOf("```");
        assertThat(body.substring(0, fenceStart)).doesNotContain("<!-- more -->");
        assertThat(body.substring(fenceStart)).contains("<!-- more -->");
        assertThat(body.indexOf("<!-- more -->")).isGreaterThan(body.indexOf("in-code.png"));
        assertThat(doc.metadata().get("description")).isEqualTo("这是摘要部分。");
        assertThat(doc.warnings()).anyMatch(w -> w.contains("Hexo"));
    }

    // ------------------------------------------------------------------ dates

    @Test
    void parsesAllRequiredDateFormatsAndConvertsToShanghai() {
        String[][] cases = {
                {"2025-08-24 01:16:02", "2025-08-24 01:16:02"},
                {"2025-08-24T01:16:02", "2025-08-24 01:16:02"},
                {"2025-08-24 01:16", "2025-08-24 01:16:00"},
                {"2025-08-24T01:16", "2025-08-24 01:16:00"},
                {"2025-08-24", "2025-08-24 00:00:00"},
                {"2025/08/24", "2025-08-24 00:00:00"},
                {"2025.08.24", "2025-08-24 00:00:00"},
                {"20250824", "2025-08-24 00:00:00"},
                {"2025-08-24T01:16:02Z", "2025-08-24 09:16:02"},
                {"2025-08-24T01:16:02+00:00", "2025-08-24 09:16:02"},
                {"2025-08-24T01:16:02+09:00", "2025-08-24 00:16:02"},
                {"2025-08-24T01:16:02+0800", "2025-08-24 01:16:02"},
                {"2025-08-24 01:16:02 +0800", "2025-08-24 01:16:02"},
                {"2025-08-24T01:16:02.123Z", "2025-08-24 09:16:02"},
                {"2025-12-31T20:00:00Z", "2026-01-01 04:00:00"},
                {"2026-03-04T08:30:00+08:00", "2026-03-04 08:30:00"}
        };
        for (String[] c : cases) {
            String raw = "---\ntitle: 日期\ndate: " + c[0] + "\n---\n\n正文";
            ImportParser.ParsedDocument doc = parser.parse("date.md", raw, null, DEFAULTS);
            assertThat(doc.metadata().get("date")).as("date: %s", c[0]).isEqualTo(c[1]);
        }
    }

    @Test
    void invalidDateWarnsAndFallsBackToMissingLogic() {
        String raw = "---\ntitle: 怪日期\ndate: not-a-date\nupdated: 2025-13-45\n---\n\n正文";
        ImportParser.ParsedDocument doc = parser.parse("2025-01-02-note.md", raw, null, DEFAULTS);
        assertThat(doc.metadata().get("date")).isEqualTo("2025-01-02 00:00:00");
        assertThat(doc.warnings()).anyMatch(w -> w.contains("无法解析日期") && w.contains("not-a-date"));
        assertThat(doc.warnings()).anyMatch(w -> w.contains("更新日期"));
        assertThat(doc.metadata()).doesNotContainKey("updated");

        String rawEmpty = "---\ntitle: 怪日期\ndate: [2025, 1]\n---\n\n正文";
        ImportParser.ParsedDocument noFallback = parser.parse("note.md", rawEmpty,
                Instant.parse("2025-02-03T04:05:06Z"), DEFAULTS);
        assertThat(noFallback.metadata().get("date")).isEqualTo("2025-02-03 12:05:06");
        assertThat(noFallback.warnings()).anyMatch(w -> w.contains("无法解析日期"));
    }

    @Test
    void publishedDateAliasAndDraftFlagWorkTogether() {
        ImportParser.ParsedDocument dated = parser.parse("a.md",
                "---\ntitle: 已发布\npublished: 2025-02-03\n---\n\n正文", null, DEFAULTS);
        assertThat(dated.metadata().get("date")).isEqualTo("2025-02-03 00:00:00");
        assertThat(dated.draftFlag()).isFalse();

        ImportParser.ParsedDocument draft = parser.parse("b.md",
                "---\ntitle: 草稿\ndraft: true\n---\n\n正文", null, DEFAULTS);
        assertThat(draft.draftFlag()).isTrue();
        assertThat(draft.metadata().get("draft")).isEqualTo(true);

        ImportParser.ParsedDocument unpublished = parser.parse("c.md",
                "---\ntitle: 未发布\npublished: false\n---\n\n正文", null, DEFAULTS);
        assertThat(unpublished.draftFlag()).isTrue();
        assertThat(unpublished.metadata().get("date")).isEqualTo("");
    }

    // ------------------------------------------------------------------ cover / image / recommend

    @Test
    void normalizesCoverMapWithDefaultsAndFocusClamp() {
        String raw = """
                ---
                title: 文章标题
                description: 这是封面使用的摘要内容
                cover:
                  subtitle: ""
                  icon: ""
                  focus: 150
                ---

                正文。
                """;
        @SuppressWarnings("unchecked")
        Map<String, Object> cover = (Map<String, Object>) parser.parse("a.md", raw, null, DEFAULTS)
                .metadata().get("cover");
        assertThat(cover).containsEntry("title", "文章标题")
                .containsEntry("subtitle", "这是封面使用的摘要内容")
                .containsEntry("icon", "ph:leaf-fill")
                .containsEntry("focus", 100);

        String custom = "---\ntitle: 文章\ndescription: 摘要\ncover:\n  title: 自定义封面\n  subtitle: 副标题\n  icon: ph:star\n  focus: 69\n---\n\n正文";
        @SuppressWarnings("unchecked")
        Map<String, Object> customCover = (Map<String, Object>) parser.parse("b.md", custom, null, DEFAULTS)
                .metadata().get("cover");
        assertThat(customCover).containsEntry("title", "自定义封面").containsEntry("subtitle", "副标题")
                .containsEntry("icon", "ph:star").containsEntry("focus", 69);

        String negative = "---\ntitle: 文章\ncover:\n  subtitle: x\n  focus: -5\n---\n\n正文";
        @SuppressWarnings("unchecked")
        Map<String, Object> negCover = (Map<String, Object>) parser.parse("c.md", negative, null, DEFAULTS)
                .metadata().get("cover");
        assertThat(negCover.get("focus")).isEqualTo(0);
    }

    @Test
    void resolvesImageFromAliasesAndCoverVariants() {
        ImportParser.ParsedDocument alias = parser.parse("a.md",
                "---\ntitle: T\nthumbnail: thumb.png\ncover: cover.png\n---\n\n正文", null, DEFAULTS);
        assertThat(alias.metadata().get("image")).isEqualTo("thumb.png");
        assertThat(alias.metadata()).doesNotContainKey("cover");

        ImportParser.ParsedDocument fromCoverString = parser.parse("b.md",
                "---\ntitle: T\ncover: cover-string.png\n---\n\n正文", null, DEFAULTS);
        assertThat(fromCoverString.metadata().get("image")).isEqualTo("cover-string.png");
        assertThat(fromCoverString.metadata()).doesNotContainKey("cover");

        ImportParser.ParsedDocument coverMapOnlyImage = parser.parse("c.md",
                "---\ntitle: T\ncover:\n  src: cover-src.png\n---\n\n正文", null, DEFAULTS);
        assertThat(coverMapOnlyImage.metadata().get("image")).isEqualTo("cover-src.png");
        assertThat(coverMapOnlyImage.metadata()).doesNotContainKey("cover");

        ImportParser.ParsedDocument both = parser.parse("d.md",
                "---\ntitle: T\ncover:\n  title: 封面标题\n  image: ci.png\n---\n\n正文", null, DEFAULTS);
        assertThat(both.metadata().get("image")).isEqualTo("ci.png");
        assertThat(both.metadata()).containsKey("cover");

        ImportParser.ParsedDocument aliases = parser.parse("e.md",
                "---\ntitle: T\nfeaturedImage: f.png\n---\n\n正文", null, DEFAULTS);
        assertThat(aliases.metadata().get("image")).isEqualTo("f.png");
    }

    @Test
    void normalizesRecommendAndTypeVariants() {
        assertThat(parser.parse("a.md", "---\ntitle: T\nfeatured: true\n---\n\nx", null, DEFAULTS)
                .metadata().get("recommend")).isEqualTo(1);
        assertThat(parser.parse("b.md", "---\ntitle: T\nrecommend: 150\n---\n\nx", null, DEFAULTS)
                .metadata().get("recommend")).isEqualTo(99);
        assertThat(parser.parse("c.md", "---\ntitle: T\nrecommend: -3\n---\n\nx", null, DEFAULTS)
                .metadata().get("recommend")).isEqualTo(0);
        assertThat(parser.parse("d.md", "---\ntitle: T\nweight: 2\n---\n\nx", null, DEFAULTS)
                .metadata().get("recommend")).isEqualTo(2);
        assertThat(parser.parse("e.md", "---\ntitle: T\nrecommend: 0\nfeatured: true\n---\n\nx", null, DEFAULTS)
                .metadata().get("recommend")).isEqualTo(0);
        assertThat(parser.parse("f.md", "---\ntitle: T\nsticky: false\n---\n\nx", null, DEFAULTS)
                .metadata().get("recommend")).isEqualTo(0);

        assertThat(parser.parse("g.md", "---\ntitle: T\ntype: 随笔\n---\n\nx", null, DEFAULTS)
                .metadata().get("type")).isEqualTo("story");
        assertThat(parser.parse("h.md", "---\ntitle: T\ntype: 生活\n---\n\nx", null, DEFAULTS)
                .metadata().get("type")).isEqualTo("story");
        assertThat(parser.parse("i.md", "---\ntitle: T\ntype: story\n---\n\nx", null, DEFAULTS)
                .metadata().get("type")).isEqualTo("story");
        assertThat(parser.parse("j.md", "---\ntitle: T\ntype: 技术\n---\n\nx", null, DEFAULTS)
                .metadata().get("type")).isEqualTo("tech");
        assertThat(parser.parse("k.md", "---\ntitle: T\n---\n\nx", null, DEFAULTS)
                .metadata().get("type")).isEqualTo("tech");
    }

    // ------------------------------------------------------------------ categories / tags

    @Test
    void splitsDedupesAndLimitsCategoriesAndTags() {
        String raw = "---\ntitle: T\ncategories: 代码，后端、工具/资源, 代码\nkeywords: \"Java, Spring Boot\"\n---\n\n正文";
        Map<String, Object> meta = parser.parse("a.md", raw, null, DEFAULTS).metadata();
        assertThat(meta.get("categories")).isEqualTo(List.of("代码", "后端", "工具", "资源"));
        assertThat(meta.get("tags")).isEqualTo(List.of("Java", "Spring Boot"));

        StringBuilder manyCats = new StringBuilder("---\ntitle: T\ncategories: ");
        for (int i = 0; i < 12; i++) {
            manyCats.append(i == 0 ? "" : ", ").append("cat").append(i);
        }
        manyCats.append("\ntags: ");
        for (int i = 0; i < 22; i++) {
            manyCats.append(i == 0 ? "[" : ", ").append("tag").append(i);
        }
        manyCats.append("]\n---\n\n正文");
        Map<String, Object> limited = parser.parse("b.md", manyCats.toString(), null, DEFAULTS).metadata();
        assertThat((List<?>) limited.get("categories")).hasSize(10);
        assertThat((List<?>) limited.get("tags")).hasSize(20);

        String longTerm = "x".repeat(40);
        Map<String, Object> truncated = parser.parse("c.md",
                "---\ntitle: T\ntags: [" + longTerm + "]\n---\n\n正文", null, DEFAULTS).metadata();
        @SuppressWarnings("unchecked")
        List<String> longTags = (List<String>) truncated.get("tags");
        assertThat(longTags).hasSize(1);
        assertThat(longTags.get(0)).hasSize(30);
    }

    @Test
    void extractsObsidianTagsFromBodyWhenFrontMatterTagsAreEmpty() {
        String raw = """
                ---
                title: 标签测试
                ---

                正文提到 #Java 和 #Spring_Boot，还有 #中文标签。

                `#inline-tag` 不算。

                ```
                # 代码里的标签
                ![[x.png]]
                ```

                # 标题行也不算
                """;
        ImportParser.ParsedDocument doc = parser.parse("tags.md", raw, null, DEFAULTS);
        @SuppressWarnings("unchecked")
        List<String> tags = (List<String>) doc.metadata().get("tags");
        assertThat(tags).containsExactly("Java", "Spring_Boot", "中文标签");
        assertThat(doc.warnings()).anyMatch(w -> w.contains("已从正文识别标签"));
        assertThat(doc.sources()).anyMatch(s -> s.contains("标签来自正文"));
    }

    // ------------------------------------------------------------------ suggestId

    @Test
    void suggestIdUsesSlugHintAndFallsBackToTitleForGenericFileNames() {
        ImportParser.ParsedDocument slugDoc = parser.parse("note.md",
                "---\ntitle: Hello World\nslug: /2025/Hello-World.html\ndate: 2025-08-24 10:00:00\n---\n\n正文",
                null, DEFAULTS);
        assertThat(slugDoc.slugHint()).isEqualTo("2025/Hello-World");
        assertThat(parser.suggestId(slugDoc, "draft/foo.md", null)).isEqualTo("draft/Hello-World");

        ImportParser.ParsedDocument generic = parser.parse("index.md",
                "---\ntitle: 我的文章\ndate: 2026-05-20 10:00:00\n---\n\n正文", null, DEFAULTS);
        assertThat(parser.suggestId(generic, "2026/index.md", null)).isEqualTo("2026/我的文章");

        ImportParser.ParsedDocument noSlug = parser.parse("2026-05-20-obsidian-note.md",
                "---\ntitle: 笔记\ndate: 2026-05-20 10:00:00\n---\n\n正文", null, DEFAULTS);
        assertThat(parser.suggestId(noSlug, "notes/2026-05-20-obsidian-note.md", null))
                .isEqualTo("notes/obsidian-note");
    }

    @Test
    void suggestIdKeepsChineseTitlesAndHonoursFolderPrefix() {
        String raw = "---\ntitle: 你好世界\ndate: 2026-05-20 10:00:00\n---\n\n正文";
        ImportParser.ParsedDocument doc = parser.parse("note.md", raw, null, DEFAULTS);
        assertThat(parser.suggestId(doc, "index.md", null)).isEqualTo("2026/你好世界");
        assertThat(parser.suggestId(doc, "index.md", options("imports/2026")))
                .isEqualTo("imports/2026/你好世界");
        assertThat(parser.suggestId(doc, "blog/content/posts/2025/hello.md", options("imports/2026")))
                .isEqualTo("imports/2026/hello");
    }

    @Test
    void suggestIdDerivesPrefixFromZipRelativePaths() {
        ImportParser.ParsedDocument doc = doc("Hello World", "2025-01-01 00:00:00");
        assertThat(parser.suggestId(doc, "blog/content/posts/2025/hello-world.md", null))
                .isEqualTo("2025/hello-world");
        assertThat(parser.suggestId(doc, "myblog/_posts/2025-01-01-hello.md", null))
                .isEqualTo("2025/hello");
        assertThat(parser.suggestId(doc, "source/_posts/2026/hello.md", null))
                .isEqualTo("2026/hello");
        assertThat(parser.suggestId(doc, "src/content/posts/2027/guide.md", null))
                .isEqualTo("2027/guide");
        assertThat(parser.suggestId(doc, "blog/2028/hello.md", null)).isEqualTo("2028/hello");
        assertThat(parser.suggestId(doc, "content/2029/hello.md", null)).isEqualTo("2029/hello");
        assertThat(parser.suggestId(doc, "docs/2030/hello.md", null)).isEqualTo("2030/hello");
        assertThat(parser.suggestId(doc, "archive/2031/hello.md", null)).isEqualTo("archive/2031/hello");
        assertThat(parser.suggestId(doc, "_drafts/hello.md", null)).isEqualTo("2025/hello");
    }

    @Test
    void suggestIdSanitizesUnsafeNamesAndLimitsLength() {
        ImportParser.ParsedDocument doc = doc("Whatever", "2026-05-20 10:00:00");
        assertThat(parser.suggestId(doc, "Sring Ai.md", null)).isEqualTo("2026/Sring-Ai");
        assertThat(parser.suggestId(doc, "..hidden.md", null)).isEqualTo("2026/hidden");
        assertThat(parser.suggestId(doc, "a:b#c%.md", null)).isEqualTo("2026/abc");
        assertThat(parser.suggestId(doc, "2026-05-20.md", null)).isEqualTo("2026/whatever");

        ImportParser.ParsedDocument punctuationTitle = doc("???", "2025-08-24 10:00:00");
        assertThat(parser.suggestId(punctuationTitle, "index.md", null))
                .isEqualTo("2025/post-0824-1000");

        String longTitle = "a".repeat(150);
        ImportParser.ParsedDocument longDoc = doc(longTitle, "2026-05-20 10:00:00");
        String longId = parser.suggestId(longDoc, "index.md", null);
        assertThat(longId.length()).isLessThanOrEqualTo(200);
        assertThat(longId).startsWith("2026/" + "a".repeat(80) + "-");
        assertThat(longId.split("/")).allSatisfy(seg -> assertThat(seg.length()).isLessThanOrEqualTo(100));

        String longPrefix = "x".repeat(120) + "/" + "y".repeat(120);
        String longBoth = parser.suggestId(longDoc, "index.md", options(longPrefix));
        assertThat(longBoth.length()).isLessThanOrEqualTo(200);
        assertThat(longBoth.split("/")).allSatisfy(seg -> assertThat(seg.length()).isLessThanOrEqualTo(100));

        ImportParser.ParsedDocument fallbackYear = doc("Hello", "");
        int year = LocalDate.now(ZoneId.of("Asia/Shanghai")).getYear();
        assertThat(parser.suggestId(fallbackYear, "index.md", null)).isEqualTo(year + "/hello");
        assertThat(parser.suggestId(null, "2025-01-01-hello.md", null)).endsWith("/hello");
    }

    // ------------------------------------------------------------------ image references

    @Test
    void findImageRefsHandlesInlineHtmlReferenceDataAndRemoteInOrder() {
        String body = "![a](img/a.png \"标题\") ![a2](img/a.png) ![b](<my img.png> 'T')\n"
                + "<img src=\"html-double.png\" alt=\"d\"> <img alt='x' src='html-single.png'>\n"
                + "![c](foo(1).png) ![d][ref] ![ref][]\n"
                + "![remote](https://example.com/r.png) ![proto](//cdn.example.com/p.png) "
                + "![data](data:image/png;base64,AAAA)\n"
                + "\n[ref]: <ref img.png> \"标题\"\n[unused]: unused.png\n";
        assertThat(parser.findImageRefs(body)).containsExactly(
                "img/a.png", "my img.png", "html-double.png", "html-single.png", "foo(1).png",
                "ref img.png", "https://example.com/r.png", "//cdn.example.com/p.png",
                "data:image/png;base64,AAAA");
    }

    @Test
    void findImageRefsIgnoresCodeAndUnreferencedDefinitions() {
        String body = "```\n![f](f.png)\n<img src=\"f2.png\">\n```\n\n"
                + "~~~\n![t](t.png)\n~~~\n\n"
                + "行内 `![i](i.png)` 和 `<img src=\"i2.png\">`。\n\n"
                + "![real](real.png)\n\n![u][missing]\n![unused]\n\n"
                + "[unused]: unused.png\n";
        assertThat(parser.findImageRefs(body)).containsExactly("real.png");
        assertThat(parser.findImageRefs(null)).isEmpty();

        String caseInsensitive = "![x][REF]\n\n[ref]: x.png";
        assertThat(parser.findImageRefs(caseInsensitive)).containsExactly("x.png");
    }

    @Test
    void rewriteImageRefsPreservesAltTitleAngleBracketsAndQuotes() {
        String body = "![a](img/a.png \"标题\") ![b](<my img.png> 'T') ![c](foo(1).png)\n"
                + "<img src=\"double.png\" alt=\"D\"> <img src='single.png' alt='S'>\n"
                + "![d][ref]\n\n  [ref]: <ref img.png> \"定义标题\"\n";
        String out = parser.rewriteImageRefs(body, url -> "https://cdn.example/" + url);
        assertThat(out).contains("![a](https://cdn.example/img/a.png \"标题\")")
                .contains("![b](<https://cdn.example/my img.png> 'T')")
                .contains("![c](https://cdn.example/foo(1).png)")
                .contains("<img src=\"https://cdn.example/double.png\" alt=\"D\">")
                .contains("<img src='https://cdn.example/single.png' alt='S'>")
                .contains("  [ref]: <https://cdn.example/ref img.png> \"定义标题\"");
        assertThat(out).contains("[ref]: <https://cdn.example/ref img.png>");
    }

    @Test
    void rewriteImageRefsLeavesNullBlankAndSameResultsUntouched() {
        String body = "![a](a.png) ![b](b.png) ![c](c.png) ![d](data:image/png;base64,AAAA)";
        String unchanged = parser.rewriteImageRefs(body, url -> {
            if (url.equals("a.png")) {
                return null;
            }
            if (url.equals("b.png")) {
                return "   ";
            }
            return url;
        });
        assertThat(unchanged).isEqualTo(body);

        String rewritten = parser.rewriteImageRefs(body, url ->
                url.startsWith("data:") ? "https://cdn.example/data.png" : url + "?v=2");
        assertThat(rewritten).contains("![a](a.png?v=2)").contains("![b](b.png?v=2)")
                .contains("![c](c.png?v=2)").contains("![d](https://cdn.example/data.png)");

        String withSpaces = parser.rewriteImageRefs("![a](a.png)", url -> "https://cdn.example/a b.png");
        assertThat(withSpaces).isEqualTo("![a](<https://cdn.example/a b.png>)");
    }

    @Test
    void rewriteImageRefsDoesNotTouchCodeAndRewritesSharedDefinitionOnce() {
        String body = "```\n![code](code.png)\n```\n\n`![inline](inline.png)`\n\n"
                + "![a][ref] ![b][ref]\n\n[ref]: ref.png\n";
        List<String> calls = new ArrayList<>();
        String out = parser.rewriteImageRefs(body, url -> {
            calls.add(url);
            return "https://cdn.example/" + url;
        });
        assertThat(out).contains("![code](code.png)").contains("`![inline](inline.png)`")
                .contains("![a][ref] ![b][ref]").contains("[ref]: https://cdn.example/ref.png");
        assertThat(calls).containsExactly("ref.png");
    }

    // ------------------------------------------------------------------ robustness

    @Test
    void malformedFrontMatterFallsBackToPlainMarkdown() {
        String raw = "---\ntitle: [unclosed\n---\n\n# 标题\n\n正文段落。";
        ImportParser.ParsedDocument doc = parser.parse("bad.md", raw, null, DEFAULTS);
        assertThat(doc.warnings()).anyMatch(w -> w.contains("Front Matter 解析失败，已按普通 Markdown 处理"));
        assertThat(doc.metadata().get("title")).isEqualTo("标题");
        assertThat(doc.body()).contains("title: [unclosed").contains("# 标题");
    }

    @Test
    void onlyFrontMatterAndWeirdTypesNeverThrow() {
        ImportParser.ParsedDocument only = parser.parse("only.md", "---\ntitle: 只有元数据\ndate: 2025-05-05\n---\n", null, DEFAULTS);
        assertThat(only.metadata().get("title")).isEqualTo("只有元数据");
        assertThat(only.body()).isEmpty();
        assertThat(only.warnings()).anyMatch(w -> w.contains("正文为空"));

        String weird = "---\ntitle:\n  - a\n  - b\ncover: [1, 2]\ntags: {a: b}\nrecommend: {x: 1}\ndate: 2025-99-99\n---\n\n正文";
        assertThatCode(() -> {
            ImportParser.ParsedDocument doc = parser.parse("weird.md", weird, null, null);
            assertThat(doc.metadata()).containsKeys("title", "description", "date", "image", "type",
                    "categories", "tags", "recommend", "draft");
            assertThat(doc.metadata().get("date")).isEqualTo("");
            assertThat(doc.warnings()).anyMatch(w -> w.contains("无法解析日期"));
        }).doesNotThrowAnyException();

        assertThatCode(() -> parser.parse("x.md", "---\n: : : invalid\n---\n", null, null))
                .doesNotThrowAnyException();
    }

    @Test
    void warnsOnMdxSyntaxAndPartiallyNullOptions() {
        String mdx = "import X from './x'\n\nexport const a = 1\n\n<Widget foo={1} />\n\n正文";
        ImportParser.ParsedDocument doc = parser.parse("post.mdx", mdx, null, null);
        assertThat(doc.format()).isEqualTo("markdown");
        assertThat(doc.warnings()).anyMatch(w -> w.contains("MDX"));
        assertThat(doc.body()).contains("import X");

        ImportParser.ParsedDocument plain = parser.parse("plain.mdx", "---\ntitle: 普通\n---\n\n正文", null, null);
        assertThat(plain.warnings()).noneMatch(w -> w.contains("MDX"));

        ImportOptions partial = new ImportOptions(null, null, null, null, null, null, null);
        ImportParser.ParsedDocument partialDoc = parser.parse("2025-03-04-post.md", "正文", null, partial);
        assertThat(partialDoc.metadata().get("date")).isEqualTo("2025-03-04 00:00:00");
        assertThat(partialDoc.metadata().get("title")).isEqualTo("post");
    }

    @Test
    void htmlEmptyDocumentAndBadEncodingInputDegradeGracefully() {
        ImportParser.ParsedDocument html = parser.parse("empty.html", "", null, null);
        assertThat(html.metadata().get("title")).isEqualTo("empty");
        assertThat(html.body()).isEmpty();
        assertThat(html.warnings()).anyMatch(w -> w.contains("HTML"));
        assertThat(html.warnings()).anyMatch(w -> w.contains("正文为空"));

        List<String> warnings = new ArrayList<>();
        String text = parser.decodeText("第一行标题\n\n正文".getBytes(Charset.forName("GBK")), warnings);
        ImportParser.ParsedDocument gbk = parser.parse("gbk-note.txt", text, null, null);
        assertThat(gbk.metadata().get("title")).isEqualTo("第一行标题");
        assertThat(gbk.body()).contains("正文");
        assertThat(gbk.format()).isEqualTo("text");
    }
}
