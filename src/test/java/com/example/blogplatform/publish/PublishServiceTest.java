package com.example.blogplatform.publish;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.domain.AuditLogRepository;
import com.example.blogplatform.domain.PublishJobRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class PublishServiceTest {

    @TempDir
    static Path temp;
    static Path root;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        root = TestFixtures.createWorkspace(temp);
        TestFixtures.configure(registry, root, temp);
    }

    @Autowired
    PublishService publish;
    @Autowired
    PublishJobRepository jobs;
    @Autowired
    AuditLogRepository auditRepository;
    @Autowired
    WorkspaceService workspace;
    @Autowired
    GitService git;

    @BeforeEach
    void resetWorkspace() throws Exception {
        TestFixtures.run(root, "git", "reset", "--hard", "HEAD");
        TestFixtures.run(root, "git", "clean", "-fd", "--", "content", "images");
        // Ensure a pending change exists and no job is active before each test.
        Files.writeString(root.resolve("content/posts/2025/new-article.md"),
                "---\ntitle: 新文章\ndate: 2025-09-01 00:00:00\ncategories: [代码]\n---\n\n正文\n", StandardCharsets.UTF_8);
        jobs.deleteAll();
    }

    @AfterEach
    void cleanupJobs() throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (publish.state().running() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        jobs.deleteAll();
    }

    private PublishModels.PublishJobView runAndWait(String type) throws Exception {
        var response = publish.start(type, "tester", false);
        long deadline = System.currentTimeMillis() + 10_000;
        PublishModels.PublishJobView job;
        do {
            job = publish.getJob(response.job().id());
            if (!ListStatus.ACTIVE.contains(job.status())) {
                return job;
            }
            Thread.sleep(50);
        } while (System.currentTimeMillis() < deadline);
        throw new AssertionError("Job did not finish in time: " + job);
    }

    private static final class ListStatus {
        static final java.util.Set<String> ACTIVE = java.util.Set.of("QUEUED", "RUNNING");
    }

    @Test
    void stateReportsPendingChangesByKind() {
        var state = publish.state();
        assertThat(state.running()).isFalse();
        assertThat(state.branch()).isEqualTo("main");
        assertThat(state.pending().articles()).isEqualTo(1);
        assertThat(state.pending().total()).isGreaterThanOrEqualTo(1);
        assertThat(state.deployEnabled()).isTrue();
        assertThat(state.siteUrl()).isEqualTo("https://blog.example.com");
    }

    @Test
    void publishJobSucceedsAndStreamsLog() throws Exception {
        PublishModels.PublishJobView job = runAndWait("PUBLISH");
        assertThat(job.status()).isEqualTo("SUCCESS");
        assertThat(job.exitCode()).isZero();
        assertThat(job.type()).isEqualTo("PUBLISH");
        assertThat(job.operator()).isEqualTo("tester");
        assertThat(job.startedAt()).isNotNull();
        assertThat(job.finishedAt()).isNotNull();
        assertThat(job.durationMs()).isNotNull();
        assertThat(job.summary()).contains("上线");

        var chunk = publish.logChunk(job.id(), 0);
        assertThat(chunk.done()).isTrue();
        assertThat(chunk.content()).contains("博客发布台").contains("publish start").contains("发布完成");
        // Incremental reading starts exactly where the previous chunk ended.
        long len = chunk.nextOffset();
        var empty = publish.logChunk(job.id(), len);
        assertThat(empty.content()).isEmpty();
        assertThat(empty.nextOffset()).isEqualTo(len);
        // Offset beyond EOF is clamped.
        assertThat(publish.logChunk(job.id(), len + 5000).nextOffset()).isEqualTo(len);

        var list = publish.listJobs(1, 10);
        assertThat(list.total()).isGreaterThanOrEqualTo(1);
        assertThat(list.items()).anyMatch(j -> j.id().equals(job.id()));
        assertThat(publish.lastSuccess()).isNotNull();
        assertThat(auditRepository.findAll()).anyMatch(a -> a.getAction().equals("PUBLISH_FINISH"));
    }

    @Test
    void fastPublishSucceedsAndCountsAsLastSuccess() throws Exception {
        PublishModels.PublishJobView job = runAndWait("FAST_PUBLISH");
        assertThat(job.status()).isEqualTo("SUCCESS");
        assertThat(job.exitCode()).isZero();
        assertThat(job.type()).isEqualTo("FAST_PUBLISH");
        assertThat(job.summary()).contains("快速发布").contains("上线");
        assertThat(publish.lastSuccess()).isNotNull();
        assertThat(publish.lastSuccess().id()).isEqualTo(job.id());
        assertThat(publish.state().lastSuccess().id()).isEqualTo(job.id());

        var chunk = publish.logChunk(job.id(), 0);
        assertThat(chunk.content()).contains("fast publish start").contains("快速发布完成");
    }

    @Test
    void fastPublishRequiresContentOnlyChanges() throws Exception {
        Files.writeString(root.resolve("blog.config.ts"), "// changed\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> publish.start("FAST_PUBLISH", "tester", false))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.getCode()).isEqualTo("FAST_PUBLISH_REQUIRES_FULL");
                    assertThat(api.getDetails().toString()).contains("blog.config.ts");
                });
        // Even with explicit confirmation, fast mode must not push non-content changes.
        assertThatThrownBy(() -> publish.start("FAST_PUBLISH", "tester", true))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("FAST_PUBLISH_REQUIRES_FULL"));
    }

    @Test
    void dryRunAndVerifyRunWithoutTouchingPendingChanges() throws Exception {
        int before = publish.pendingChanges().total();
        var dry = runAndWait("DRY_RUN");
        assertThat(dry.status()).isEqualTo("SUCCESS");
        assertThat(dry.type()).isEqualTo("DRY_RUN");
        assertThat(publish.pendingChanges().total()).isEqualTo(before);
        var verify = runAndWait("VERIFY");
        assertThat(verify.status()).isEqualTo("SUCCESS");
        assertThat(verify.summary()).contains("核验");
    }

    @Test
    void nothingToPublishIsRejected() throws Exception {
        TestFixtures.run(root, "git", "add", "-A");
        TestFixtures.run(root, "git", "commit", "-qm", "clean");
        assertThatThrownBy(() -> publish.start("PUBLISH", "tester", false))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("NOTHING_TO_PUBLISH"));
    }

    @Test
    void unrelatedChangesRequireExplicitConfirmation() throws Exception {
        // Modify a non-content file (e.g. a config) in the dirty working tree.
        try {
            Files.writeString(root.resolve("blog.config.ts"), "// changed\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertThatThrownBy(() -> publish.start("PUBLISH", "tester", false))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.getCode()).isEqualTo("UNRELATED_CHANGES");
                    assertThat(api.getDetails().toString()).contains("blog.config.ts");
                });
        // Dry-run is always allowed with unrelated changes.
        long dryId = publish.start("DRY_RUN", "tester", false).job().id();
        assertThatThrownBy(() -> publish.start("PUBLISH", "tester", true))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("JOB_RUNNING"));
        long deadline = System.currentTimeMillis() + 10_000;
        while (publish.state().running() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(publish.getJob(dryId).status()).isEqualTo("SUCCESS");
    }

    @Test
    void invalidJobTypesAreRejected() {
        assertThatThrownBy(() -> publish.start("DELETE_ALL", "tester", false))
                .isInstanceOf(ApiException.class).hasMessageContaining("任务类型");
        assertThatThrownBy(() -> publish.cancel(999999, "tester"))
                .isInstanceOf(ApiException.class).hasMessageContaining("不存在");
    }
}
