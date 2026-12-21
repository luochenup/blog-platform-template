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

class MomentServiceTest {

    @TempDir
    Path temp;

    private MomentService moments;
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
        moments = new MomentService(workspace, new FrontmatterService(), new GitService(workspace));
    }

    @Test
    void listsMomentsSortedByDateAndReportsPendingState() throws Exception {
        MomentModels.MomentList list = moments.list(null, null, "date_desc", 1, 20);
        assertThat(list.all()).isEqualTo(2);
        assertThat(list.items()).extracting(MomentModels.Moment::id)
                .containsExactly("2025-08-30-1730", "咖啡时光");
        assertThat(list.items().get(0).needsPublish()).isFalse();
        assertThat(list.items().get(0).date()).isEqualTo("2025-08-30T17:30:00");
        assertThat(list.items().get(0).location()).isEqualTo("郑州");
        MomentModels.Moment coffee = list.items().get(1);
        assertThat(coffee.title()).isEqualTo("咖啡时光");
        assertThat(coffee.tags()).containsExactly("咖啡", "生活");
        assertThat(coffee.body()).isEqualTo("正文段落保留。");
        assertThat(coffee.publicUrl()).contains("/novel#moment-date-2025-01-25");
        assertThat(list.tags()).containsExactlyInAnyOrder("咖啡", "生活");

        // A new file is a pending "moment" change; deleted/untracked is reflected too.
        moments.create(new MomentModels.MomentRequest(null, "西安之行，启动！", null,
                "2025-09-27 12:30:00", null, null, null, null, null, null, null, null));
        MomentModels.Moment top = moments.list(null, null, "date_desc", 1, 20).items().get(0);
        assertThat(top.content()).isEqualTo("西安之行，启动！");
        assertThat(top.needsPublish()).isTrue();
        assertThat(top.gitStatus()).isNotBlank();
    }

    @Test
    void filtersSearchesAndPaginates() {
        assertThat(moments.list("咖啡", null, null, 1, 20).items()).extracting(MomentModels.Moment::id)
                .containsExactly("咖啡时光");
        assertThat(moments.list(null, "生活", null, 1, 20).items()).extracting(MomentModels.Moment::id)
                .containsExactly("咖啡时光");
        assertThat(moments.list("oncall", null, null, 1, 20).items()).hasSize(1);
        assertThat(moments.list(null, null, "date_asc", 1, 20).items()).extracting(MomentModels.Moment::id)
                .containsExactly("咖啡时光", "2025-08-30-1730");
        assertThat(moments.list(null, null, "date_desc", 2, 1).items()).extracting(MomentModels.Moment::id)
                .containsExactly("咖啡时光");
    }

    @Test
    void createsMomentWithGeneratedIdAndWritesNuxtCompatibleFrontmatter() throws Exception {
        MomentModels.Moment created = moments.create(new MomentModels.MomentRequest(
                "傍晚的云", "今天的晚霞特别好看。", "随手记录", "2026-12-20 18:30", "郑州", "平静", "晴天",
                List.of("日常", "晚霞"), "https://images.example.com/images/sky.png",
                List.of("https://example.com/v.mp4"), List.of("/img/posts/poster.webp"), ""));
        assertThat(created.id()).isEqualTo("2026-12-20-1830");
        Path file = root.resolve("content/novel/2026-12-20-1830.md");
        assertThat(file).exists();
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(raw).contains("title: 傍晚的云").contains("date: 2026-12-20T18:30:00")
                .contains("content: 今天的晚霞特别好看。").contains("mood: 平静").contains("weather: 晴天")
                .contains("location: 郑州").contains("videoPosters");
        assertThat(created.needsPublish()).isTrue();
        assertThat(created.gitStatus()).isNotNull();
        assertThat(created.publicUrl()).endsWith("/novel#moment-date-2026-12-20");

        // Listing finds it, and a second moment in the same minute gets a suffix.
        MomentModels.Moment second = moments.create(new MomentModels.MomentRequest(
                null, "再来一条。", null, "2026-12-20 18:30", null, null, null, List.of(), null, null, null, ""));
        assertThat(second.id()).isEqualTo("2026-12-20-1830-2");
        assertThat(moments.list(null, null, null, 1, 50).all()).isEqualTo(4);
    }

    @Test
    void updatePreservesUnknownFieldsAndBodyAndClearsWhenRequested() throws Exception {
        Path file = root.resolve("content/novel/咖啡时光.md");
        String before = Files.readString(file, StandardCharsets.UTF_8);
        String augmented = before.replaceFirst("updated: [^\n]+\n", "updated: 2025-01-25T14:30:00\nrecommend: 3\ncover_revert: true\n");
        assertThat(augmented).contains("recommend: 3");
        Files.writeString(file, augmented, StandardCharsets.UTF_8);

        // Partial request: null fields (title/description/image/video/...) stay untouched.
        MomentModels.Moment updated = moments.update("咖啡时光", new MomentModels.MomentRequest(
                null, "重新写一下咖啡时光。", null, null, null, null, null, null, null, null, null, null));
        assertThat(updated.content()).isEqualTo("重新写一下咖啡时光。");
        assertThat(updated.title()).isEqualTo("咖啡时光");
        assertThat(updated.mood()).isEqualTo("满足");
        assertThat(updated.tags()).containsExactly("咖啡", "生活");
        assertThat(updated.body()).isEqualTo("正文段落保留。");
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(raw).contains("recommend: 3").contains("cover_revert: true")
                .contains("正文段落保留。");
        assertThat(updated.updated()).isNotBlank();

        // Explicit empty values clear fields; date/tags are rewritten.
        MomentModels.Moment cleared = moments.update("咖啡时光", new MomentModels.MomentRequest(
                "", "只剩内容", "", "2025-02-01 08:00", "", "", "",
                List.of("只留一个"), "", List.of(), List.of(), ""));
        assertThat(cleared.title()).isEmpty();
        assertThat(cleared.location()).isEmpty();
        assertThat(cleared.mood()).isEmpty();
        assertThat(cleared.tags()).containsExactly("只留一个");
        assertThat(cleared.date()).isEqualTo("2025-02-01T08:00:00");
        assertThat(cleared.body()).isEmpty();
        String after = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(after).doesNotContain("location:").doesNotContain("mood:").doesNotContain("description:")
                .contains("recommend: 3");
    }

    @Test
    void deleteBacksUpFileIntoDataDirectory() throws Exception {
        Path file = root.resolve("content/novel/咖啡时光.md");
        assertThat(file).exists();
        moments.delete("咖啡时光");
        assertThat(file).doesNotExist();
        try (var stream = Files.walk(temp.resolve("data/trash"))) {
            assertThat(stream.anyMatch(p -> p.getFileName().toString().equals("咖啡时光.md"))).isTrue();
        }
        assertThatThrownBy(() -> moments.get("咖啡时光"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("MOMENT_NOT_FOUND"));
    }

    @Test
    void rejectsInvalidIdsAndDates() {
        assertThatThrownBy(() -> moments.get("../content")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> moments.get("..%2Fsecret")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> moments.update("不存在", new MomentModels.MomentRequest(
                null, "内容", null, null, null, null, null, null, null, null, null, null)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> moments.create(new MomentModels.MomentRequest(
                null, "内容", null, "not-a-date", null, null, null, null, null, null, null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INVALID_DATE"));
    }

    @Test
    void malformedMomentDoesNotBreakListing() throws Exception {
        Files.writeString(root.resolve("content/novel/坏掉的.md"), "---\ntitle: [unclosed\n---\n", StandardCharsets.UTF_8);
        MomentModels.MomentList list = moments.list(null, null, null, 1, 50);
        assertThat(list.all()).isEqualTo(3);
        assertThat(list.items()).anyMatch(m -> m.id().equals("坏掉的"));
    }
}
