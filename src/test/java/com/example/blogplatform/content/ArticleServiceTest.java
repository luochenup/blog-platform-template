package com.example.blogplatform.content;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArticleServiceTest {

    @TempDir
    Path temp;

    private ArticleService service;
    private WorkspaceService workspace;
    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        root = TestFixtures.createWorkspace(temp);
        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(root.toString());
        props.setDataDir(temp.resolve("data").toString());
        workspace = new WorkspaceService(props);
        workspace.prepare();
        GitService git = new GitService(workspace);
        service = new ArticleService(workspace, new FrontmatterService(), new MarkdownService(), git, new SlugService());
    }

    private ArticleModels.ArticleRequest request(String title, String body) {
        return new ArticleModels.ArticleRequest(null, title, "摘要", "2026-12-19 22:00:00",
                "", "tech", List.of("代码", " 代码 ", " "), List.of("Java", "新标签"),
                2, new ArticleModels.Cover("封面", "副标题", "ph:leaf-fill", 35), body);
    }

    @Test
    void listsPublishedArticlesWithUrlAndFrontmatter() {
        List<ArticleModels.ArticleSummary> list = service.list("published", null, null, "updated_desc");
        assertThat(list).hasSize(2);
        ArticleModels.ArticleSummary ai = list.stream().filter(a -> a.id().equals("2025/Sring Ai")).findFirst().orElseThrow();
        assertThat(ai.urlPath()).isEqualTo("/2025/sring-ai");
        assertThat(ai.publicUrl()).isEqualTo("https://blog.example.com/2025/sring-ai");
        assertThat(ai.needsPublish()).isFalse();
        assertThat(ai.categories()).containsExactly("代码");
        ArticleModels.ArticleDetail hello = service.getPublished("2025/hello-world");
        assertThat(hello.cover()).isNotNull();
        assertThat(hello.cover().focus()).isEqualTo(40);
        assertThat(hello.body()).contains("正文内容");
        assertThat(hello.urlPath()).isEqualTo("/2025/hello-world");
    }

    @Test
    void searchesFiltersAndSorts() {
        assertThat(service.list("all", "spring", null, null)).hasSize(1);
        assertThat(service.list("all", null, "代码", null)).hasSize(2);
        assertThat(service.list("all", null, null, "title_asc").get(0).title()).isEqualTo("Spring AI 入门");
        assertThat(service.list("all", null, "不存在", null)).isEmpty();
        assertThatThrownBy(() -> service.list("bogus", null, null, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("status");
    }

    @Test
    void taxonomyCountsCategoriesAndTags() {
        ArticleModels.Taxonomy taxonomy = service.taxonomy();
        assertThat(taxonomy.categories()).extracting(ArticleModels.TaxonomyItem::name).contains("代码");
        assertThat(taxonomy.tags()).extracting(ArticleModels.TaxonomyItem::name).contains("Java", "后端", "AI");
    }

    @Test
    void updatePublishedPreservesUnknownFieldsAndBumpsUpdated() throws Exception {
        String path = "content/posts/2025/hello-world.md";
        Files.writeString(root.resolve(path), Files.readString(root.resolve(path)).replace("---\n\n## 标题", "aside: [toc]\n---\n\n## 标题"));
        var updated = service.updatePublished("2025/hello-world", request("新标题", "## 新正文\n\n内容"));
        assertThat(updated.title()).isEqualTo("新标题");
        assertThat(updated.body()).contains("## 新正文");
        assertThat(updated.categories()).containsExactly("代码");
        assertThat(updated.tags()).containsExactly("Java", "新标签");
        assertThat(updated.recommend()).isEqualTo(2);
        assertThat(updated.cover().focus()).isEqualTo(35);
        String raw = Files.readString(root.resolve(path));
        assertThat(raw).contains("aside:").contains("title: 新标题");
        assertThat(updated.updated()).isNotBlank();
    }

    @Test
    void draftLifecycleCreatesThenPromotesThenUnpublishes() {
        String id = "2026/first-draft";
        var draft = service.saveDraft(id, request("草稿标题", "草稿正文"));
        assertThat(draft.status()).isEqualTo("DRAFT");
        assertThat(draft.publicUrl()).isNull();
        assertThat(draft.origin()).isEqualTo("local");
        assertThat(service.list("draft", "草稿", null, null)).hasSize(1);
        assertThat(Files.exists(workspace.draftsDir().resolve("2026/first-draft.md"))).isTrue();

        // Saving the draft again updates in place rather than duplicating.
        var second = service.saveDraft(id, request("草稿标题 v2", "草稿正文"));
        assertThat(second.title()).isEqualTo("草稿标题 v2");
        assertThat(service.list("draft", null, null, null)).hasSize(1);

        var promoted = service.publishDraft(id);
        assertThat(promoted.article().status()).isEqualTo("PUBLISHED");
        assertThat(promoted.article().publicUrl()).isEqualTo("https://blog.example.com/2026/first-draft");
        assertThat(Files.exists(root.resolve("content/posts/2026/first-draft.md"))).isTrue();
        assertThat(service.list("draft", null, null, null)).isEmpty();

        var unpublished = service.unpublish(id);
        assertThat(unpublished.draft().status()).isEqualTo("DRAFT");
        assertThat(Files.exists(root.resolve("content/posts/2026/first-draft.md"))).isFalse();
        assertThat(Files.exists(workspace.draftsDir().resolve("2026/first-draft.md"))).isTrue();
    }

    @Test
    void draftCannotShadowPublishedArticle() {
        assertThatThrownBy(() -> service.saveDraft("2025/hello-world", request("x", "body")))
                .isInstanceOf(ApiException.class).hasMessageContaining("已存在");
        assertThatThrownBy(() -> service.publishDraft("missing"))
                .isInstanceOf(ApiException.class).hasMessageContaining("不存在");
    }

    @Test
    void rejectsTraversalAndBadIds() {
        for (String bad : List.of("../evil", "/etc/passwd", "a/../../b", ".hidden/x", "a//b", "a/", "test")) {
            assertThatThrownBy(() -> service.saveDraft(bad, request("x", "body")))
                    .as("id %s", bad).isInstanceOf(ApiException.class);
        }
        assertThatThrownBy(() -> service.getPublished("../../etc/passwd"))
                .isInstanceOf(ApiException.class);
        assertThat(service.list("all", null, null, null)).hasSize(2);
    }

    @Test
    void missingDraftIdGeneratesSlugFromTitle() {
        var draft = service.saveDraft(null, request("Hello 2026 你好", "body"));
        assertThat(draft.id()).isEqualTo("2026/hello-2026");
    }

    @Test
    void deleteBacksUpFileAndRecordsGitChange() throws Exception {
        service.deletePublished("2025/hello-world");
        assertThat(Files.exists(root.resolve("content/posts/2025/hello-world.md"))).isFalse();
        try (var stream = Files.walk(temp.resolve("data/trash"))) {
            assertThat(stream.anyMatch(p -> p.toString().endsWith("content/posts/2025/hello-world.md"))).isTrue();
        }
        assertThat(service.list("published", null, null, null)).hasSize(1);

        var draft = service.saveDraft("2026/temp", request("临时草稿", "body"));
        service.deleteDraft(draft.id());
        assertThat(Files.exists(workspace.draftsDir().resolve("2026/temp.md"))).isFalse();
    }

    @Test
    void invalidDateAndMalformedFrontmatterAreReported() throws Exception {
        var badDate = new ArticleModels.ArticleRequest(null, "标题", "", "not-a-date", "", "tech",
                List.of(), List.of(), 0, null, "body");
        assertThatThrownBy(() -> service.updatePublished("2025/hello-world", badDate))
                .isInstanceOf(ApiException.class).hasMessageContaining("日期");
        Files.writeString(root.resolve("content/posts/2025/Sring Ai.md"), "---\ntitle: [broken\n---\nbody");
        // A malformed file must not break the list endpoint.
        List<ArticleModels.ArticleSummary> list = service.list("all", null, null, null);
        assertThat(list).anyMatch(a -> a.description().contains("解析失败"));
    }

    @Test
    void emptyBodyAndDefaultCategoryAreHandled() throws Exception {
        var req = new ArticleModels.ArticleRequest(null, "无正文", "", "", "", "", null, null, null, null, "");
        var saved = service.saveDraft("2026/empty", req);
        assertThat(saved.body()).isEmpty();
        assertThat(saved.categories()).containsExactly("未分类");
        assertThat(saved.wordCount()).isZero();
    }
}
