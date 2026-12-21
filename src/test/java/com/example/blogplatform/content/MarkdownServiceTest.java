package com.example.blogplatform.content;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MarkdownServiceTest {

    private final MarkdownService service = new MarkdownService();

    @Test
    void rendersCommonMarkdown() {
        String html = service.renderSafe("## 标题\n\n**加粗** 与 *斜体*，~~删除线~~\n\n- 一\n- 二\n\n| A | B |\n|---|---|\n| 1 | 2 |");
        assertThat(html).contains("<h2>标题</h2>").contains("<strong>加粗</strong>")
                .contains("<em>斜体</em>").contains("<del>删除线</del>")
                .contains("<ul>").contains("<table>").contains("<th>A</th>");
    }

    @Test
    void stripsScriptsAndEventHandlers() {
        String html = service.renderSafe("<script>alert(1)</script>\n\n<img src=x onerror=alert(1)>\n\n[点我](javascript:alert(1))");
        assertThat(html).doesNotContain("<script").doesNotContain("<img src=x").doesNotContain("javascript:");
    }

    @Test
    void externalLinksAreHardened() {
        String html = service.renderSafe("[外部](https://example.com)");
        assertThat(html).contains("target=\"_blank\"").contains("rel=\"noopener noreferrer nofollow\"");
    }

    @Test
    void countsChineseCharactersAndEnglishWords() {
        assertThat(service.wordCount("你好世界")).isEqualTo(4);
        assertThat(service.wordCount("Hello world 你好")).isEqualTo(4);
        assertThat(service.wordCount("```java\nint a = 1;\n```\n正文")).isEqualTo(2);
        assertThat(service.wordCount("![图](https://example.com/a.png) 文本")).isEqualTo(2);
        assertThat(service.readingMinutes(0)).isEqualTo(1);
        assertThat(service.readingMinutes(701)).isEqualTo(3);
    }

    @Test
    void keepsRelativeImageUrlsForImportPreviewButRejectsUnsafeSchemes() {
        String html = service.renderSafe("![本地](/api/imports/staging/imp-20260101-abcdef/asset/images/a.png)\n\n![坏图](javascript:alert(1))");
        assertThat(html).contains("src=\"/api/imports/staging/imp-20260101-abcdef/asset/images/a.png\"");
        assertThat(html).doesNotContain("javascript:");
        String external = service.renderSafe("![图](https://images.example.com/images/a.png)");
        assertThat(external).contains("src=\"https://images.example.com/images/a.png\"");
    }

    @Test
    void previewReturnsHtmlAndStats() {
        var response = service.preview("## 标题\n\n正文");
        assertThat(response.html()).contains("<h2>标题</h2>");
        assertThat(response.wordCount()).isEqualTo(4);
        assertThat(response.readingMinutes()).isEqualTo(1);
    }
}
