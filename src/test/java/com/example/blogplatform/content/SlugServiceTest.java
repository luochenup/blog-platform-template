package com.example.blogplatform.content;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SlugServiceTest {

    private final SlugService slug = new SlugService();

    @Test
    void mirrorsNuxtContentSlugsForExistingPosts() {
        assertThat(slug.urlPathForPostId("2025/Sring Ai")).isEqualTo("/2025/sring-ai");
        assertThat(slug.urlPathForPostId("2025/WebMagic")).isEqualTo("/2025/webmagic");
        assertThat(slug.urlPathForPostId("2023/OceanBase 介绍")).isEqualTo("/2023/oceanbase");
        assertThat(slug.urlPathForPostId("2025/ruoyi")).isEqualTo("/2025/ruoyi");
        assertThat(slug.urlPathForPostId("2026/hello-world")).isEqualTo("/2026/hello-world");
    }

    @Test
    void collapsesSeparatorsAndKeepsNumbers() {
        assertThat(slug.slugify("  Hello   World!! ")).isEqualTo("hello-world");
        assertThat(slug.slugify("C++ 入门 2026")).isEqualTo("c-2026");
        assertThat(slug.slugify("A_B.C")).isEqualTo("a-b-c");
    }
}
