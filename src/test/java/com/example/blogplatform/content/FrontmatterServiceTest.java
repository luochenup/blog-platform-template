package com.example.blogplatform.content;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FrontmatterServiceTest {

    private final FrontmatterService service = new FrontmatterService();

    @Test
    void parsesLeadingBlankLinesAndBody() {
        String raw = "\n\n---\n\ntitle: 轮播滑块\n\ndate: 2025-09-05 14:29:02\n\ncategories: [魔改]\n\nrecommend: 3\n\n---\n\n## 正文\n\nhello\n";
        FrontmatterService.Parsed parsed = service.parse(raw);
        assertThat(parsed.data()).containsEntry("title", "轮播滑块");
        assertThat(parsed.data().get("date").toString()).contains("2025-09-05");
        assertThat(parsed.body()).startsWith("## 正文");
    }

    @Test
    void parsesNestedCoverAndArrays() {
        String raw = "---\ntitle: 若依框架\ndate: 2025-08-24 01:16:02\ncover:\n  title: RuoYi\n  subtitle: 前后端分离实践\n  icon: ph:squares-four-fill\n  focus: 69\ncategories: [代码]\ntags: [代码, 后端, 框架]\nrecommend: true\n---\n\nbody";
        FrontmatterService.Parsed parsed = service.parse(raw);
        assertThat(parsed.data().get("tags")).isEqualTo(List.of("代码", "后端", "框架"));
        assertThat(parsed.data().get("recommend")).isEqualTo(Boolean.TRUE);
        @SuppressWarnings("unchecked")
        Map<String, Object> cover = (Map<String, Object>) parsed.data().get("cover");
        assertThat(cover).containsEntry("title", "RuoYi").containsEntry("focus", 69);
        assertThat(parsed.body()).isEqualTo("body");
    }

    @Test
    void handlesCrlfAndMissingFrontmatter() {
        FrontmatterService.Parsed parsed = service.parse("---\r\ntitle: Test\r\n---\r\n\r\nBody");
        assertThat(parsed.data()).containsEntry("title", "Test");
        assertThat(parsed.body()).isEqualTo("Body");
        FrontmatterService.Parsed plain = service.parse("just markdown");
        assertThat(plain.data()).isEmpty();
        assertThat(plain.body()).isEqualTo("just markdown");
    }

    @Test
    void invalidYamlIsRejectedWithFriendlyMessage() {
        assertThatThrownBy(() -> service.parse("---\ntitle: [unclosed\n---\nbody"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("front matter");
    }

    @Test
    void roundTripKeepsUnknownFieldsAndStableDateStrings() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("title", "标题");
        data.put("date", "2025-08-24 01:16:02");
        data.put("categories", List.of("代码"));
        data.put("tags", List.of("Java", "后端"));
        data.put("recommend", 2);
        data.put("cover", Map.of("title", "T", "subtitle", "S", "icon", "ph:leaf", "focus", 20));
        data.put("customField", "保留我");
        String composed = service.compose(data, "## 正文\n\n内容");
        assertThat(composed).startsWith("---\n").contains("title: 标题").contains("date: 2025-08-24 01:16:02");
        assertThat(composed).contains("customField: 保留我").doesNotContain("draft");
        FrontmatterService.Parsed reparsed = service.parse(composed);
        assertThat(reparsed.data()).containsEntry("title", "标题").containsEntry("customField", "保留我");
        assertThat(reparsed.body()).startsWith("## 正文\n\n内容");
    }
}
