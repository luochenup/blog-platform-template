package com.example.blogplatform.publish;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.domain.PublishJob;
import com.example.blogplatform.domain.PublishJobRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers the "diagnose → repair → promote original job" loop for the exact
 * production incident: build + push succeeded, online verification was hit by
 * an unstable gateway, and the platform restarted before the task finished.
 */
@SpringBootTest
class PublishRepairTest {

    @TempDir
    static Path temp;
    static Path root;
    static Path origin;
    static Path verifyCalls;
    static HttpServer site;
    static String head;
    static final AtomicReference<String> siteRevision = new AtomicReference<>();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        root = TestFixtures.createWorkspace(temp);
        origin = temp.resolve("origin.git");
        verifyCalls = temp.resolve("verify-calls.log");
        TestFixtures.run(root, "git", "init", "--bare", "-q", origin.toString());
        TestFixtures.run(root, "git", "remote", "add", "origin", origin.toString());
        TestFixtures.run(root, "git", "push", "-q", "origin", "main");
        head = TestFixtures.runCapture(root, "git", "rev-parse", "HEAD").trim();
        siteRevision.set(head);
        site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            int status = 200;
            if (path.equals("/api/health")) {
                body = "{\"status\":\"healthy\",\"collections\":{\"posts\":{\"accessible\":true}}}";
            } else if (path.equals("/api/stats")) {
                body = "{\"total\":{\"posts\":1}}";
            } else if (path.equals("/articles")) {
                body = "<html><head><meta name=\"blog-revision\" content=\"" + siteRevision.get() + "\"></head>"
                        + "<body><div class=\"article-row\">a</div></body></html>";
            } else {
                body = "<html><head><meta name=\"blog-revision\" content=\"" + siteRevision.get() + "\"></head>"
                        + "<body><div class=\"about-page\">home</div></body></html>";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        site.start();

        registry.add("platform.workspace-root", root::toString);
        registry.add("platform.data-dir", () -> temp.resolve("data").toString());
        registry.add("platform.admin.password", () -> "Test-Admin-2026!");
        registry.add("platform.site-url", () -> "http://127.0.0.1:" + site.getAddress().getPort());
        String dbName = "blog-platform-" + java.util.UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        registry.add("platform.deploy.enabled", () -> "true");
        registry.add("platform.deploy.auto-repair", () -> "true");
        registry.add("platform.deploy.auto-repair-max-attempts", () -> "2");
        registry.add("platform.deploy.publish-command", () -> "printf 'publish should not be called\\n'; exit 9");
        registry.add("platform.deploy.fast-publish-command", () -> "printf 'fast publish should not be called\\n'; exit 9");
        registry.add("platform.deploy.dry-run-command", () -> "printf 'dry run\\n'; exit 0");
        registry.add("platform.deploy.verify-command", () -> "printf 'verify ok\\n' >> '" + verifyCalls + "'; printf '已上线 测试版本，首页、文章列表、统计数据和健康检查均通过。\\n'");
        registry.add("platform.deploy.timeout-minutes", () -> "1");
    }

    @Autowired
    PublishService publish;
    @Autowired
    PublishJobRepository jobs;
    @Autowired
    PlatformProperties properties;
    @Autowired
    WorkspaceService workspace;

    @BeforeEach
    void reset() throws Exception {
        properties.getDeploy().setAutoRepair(true);
        properties.getDeploy().setAutoRepairMaxAttempts(2);
        TestFixtures.run(root, "git", "reset", "--hard", "HEAD");
        TestFixtures.run(root, "git", "clean", "-fd", "--", "content", "images");
        jobs.deleteAll();
        Files.deleteIfExists(verifyCalls);
        siteRevision.set(head);
    }

    @AfterEach
    void cleanup() throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while ((publish.state().running() || !jobs.findByStatusIn(List.of("QUEUED", "RUNNING")).isEmpty())
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
    }

    private PublishJob seedFailedPublish(String errorMessage, String logBody, String categoryHint) {
        PublishJob job = new PublishJob();
        job.setType("PUBLISH");
        job.setStatus("FAILED");
        job.setOperator("admin");
        job.setCommitBefore("acb81dfe6680149ce7c06daad128c813ff9bbc62");
        job.setCreatedAt(Instant.now().minusSeconds(600));
        job.setStartedAt(Instant.now().minusSeconds(590));
        job.setFinishedAt(Instant.now().minusSeconds(120));
        job.setDurationMs(470_000L);
        job.setSummary("执行失败");
        job.setErrorMessage(errorMessage);
        job = jobs.save(job);
        job.setLogFile("job-" + job.getId() + ".log");
        jobs.save(job);
        try {
            Files.createDirectories(workspace.logsDir());
            Files.writeString(workspace.logsDir().resolve("job-" + job.getId() + ".log"), logBody, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return job;
    }

    private static String interruptedLog() {
        return "博客发布台 · 正式发布\n"
                + "已推送 " + head.substring(0, 10) + "，正在等待 托管平台 部署。\n"
                + "等待新版首页及健康接口就绪，10 秒后复查…\n"
                + "curl: (56) The requested URL returned error: 502\n"
                + "curl: (28) Operation timed out after 15006 milliseconds with 0 bytes received\n"
                + "等待新版首页及健康接口就绪，10 秒后复查…\n";
    }

    private static String gatewayVerifyLog() {
        return "博客发布台 · 正式发布\n"
                + "已推送 " + head.substring(0, 10) + "，正在等待 托管平台 部署。\n"
                + "等待新版首页及健康接口就绪，10 秒后复查…\n"
                + "curl: (56) The requested URL returned error: 502\n"
                + "curl: (28) Operation timed out after 15006 milliseconds with 0 bytes received\n"
                + "错误：尚未确认新版上线。稍后运行 ./deploy.sh --verify 即可复查，无需重复推送。\n";
    }

    private PublishJob awaitJob(java.util.function.Predicate<PublishJob> condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        PublishJob last = null;
        while (System.currentTimeMillis() < deadline) {
            List<PublishJob> all = jobs.findAll();
            all.sort(Comparator.comparing(PublishJob::getId));
            for (PublishJob job : all) {
                last = job;
                if (condition.test(job)) {
                    return job;
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for job condition. Last=" + last + ", jobs=" + jobs.findAll());
    }

    @Test
    void interruptedPublishIsDiagnosedAndAutomaticallyRepairedByVerifyOnly() throws Exception {
        PublishJob failed = seedFailedPublish(
                "平台服务在任务执行期间重启，任务已中断；请检查日志并重新发起。", interruptedLog(), "INTERRUPTED_RESTART");

        // Simulate the next platform start: the old failed job is picked up, diagnosed and repaired.
        publish.recoverInterruptedJobs();

        PublishJob repaired = awaitJob(j -> "SUCCESS".equals(j.getStatus()) && j.getId().equals(failed.getId()), 15_000);
        assertThat(repaired.getDiagnosisTitle()).contains("平台重启");
        assertThat(repaired.getFailureCategory()).isEqualTo("INTERRUPTED_RESTART");
        assertThat(repaired.getDiagnosisDetail()).contains("只读线上核验");
        assertThat(repaired.getSummary()).isEqualTo("已自动修复并确认上线");

        List<PublishJob> children = jobs.findByRepairOfOrderByIdAsc(failed.getId());
        assertThat(children).hasSize(1);
        PublishJob repair = children.get(0);
        assertThat(repair.getType()).isEqualTo("VERIFY");
        assertThat(repair.getAutoRepair()).isTrue();
        assertThat(repair.getAutoRepairAttempt()).isEqualTo(1);
        assertThat(repair.getStatus()).isEqualTo("SUCCESS");
        // The repair never rebuilt or pushed: only the read-only verify command ran.
        assertThat(Files.readString(verifyCalls)).contains("verify ok");
    }

    @Test
    void gatewayTimeoutAfterPushIsDiagnosedAsAlreadyLiveAndRepairedWithoutRepublish() throws Exception {
        PublishJob failed = seedFailedPublish(
                "命令以退出码 1 结束，请查看任务日志", gatewayVerifyLog(), "VERIFY_INCOMPLETE");

        publish.recoverInterruptedJobs();

        PublishJob repaired = awaitJob(j -> "SUCCESS".equals(j.getStatus()) && j.getId().equals(failed.getId()), 15_000);
        assertThat(repaired.getFailureCategory()).isEqualTo("VERIFY_INCOMPLETE");
        assertThat(repaired.getDiagnosisTitle()).contains("新版已上线");
        List<PublishJob> children = jobs.findByRepairOfOrderByIdAsc(failed.getId());
        assertThat(children).hasSize(1);
        assertThat(children.get(0).getType()).isEqualTo("VERIFY");
        assertThat(children.get(0).getStatus()).isEqualTo("SUCCESS");
    }

    @Test
    void manualRepairWorksWhenAutomaticRepairIsDisabled() throws Exception {
        properties.getDeploy().setAutoRepair(false);
        PublishJob failed = seedFailedPublish(
                "平台服务在任务执行期间重启，任务已中断；请检查日志并重新发起。", interruptedLog(), "INTERRUPTED_RESTART");

        publish.recoverInterruptedJobs();
        // Wait for diagnosis to be persisted, without auto-repair creating a child.
        awaitJob(j -> j.getId().equals(failed.getId()) && j.getDiagnosisTitle() != null, 10_000);
        Thread.sleep(400);
        assertThat(jobs.findByRepairOfOrderByIdAsc(failed.getId())).isEmpty();

        PublishModels.RepairResponse response = publish.repair(failed.getId(), "tester", false);
        assertThat(response.job().type()).isEqualTo("VERIFY");
        assertThat(response.job().repairOf()).isEqualTo(failed.getId());
        assertThat(response.diagnosis().repairable()).isTrue();

        awaitJob(j -> "SUCCESS".equals(j.getStatus()) && j.getId().equals(failed.getId()), 15_000);
        assertThat(jobs.findByRepairOfOrderByIdAsc(failed.getId())).hasSize(1);
        assertThat(Files.readString(verifyCalls)).contains("verify ok");
    }

    @Test
    void buildFailureIsDiagnosedButNeverAutoRepaired() throws Exception {
        PublishJob failed = seedFailedPublish(
                "命令以退出码 1 结束，请查看任务日志",
                "博客发布台 · 正式发布\n"
                        + "FAIL tests/twikoo-proxy.test.mjs\n"
                        + "Tests failed: 1 failed, 132 passed\n"
                        + "ERR_PNPM_RECURSIVE_RUN_FIRST_FAIL\n",
                "BUILD_OR_TEST_FAILED");

        publish.recoverInterruptedJobs();
        PublishJob diagnosed = awaitJob(j -> j.getId().equals(failed.getId()) && j.getDiagnosisTitle() != null, 10_000);
        assertThat(diagnosed.getFailureCategory()).isEqualTo("BUILD_OR_TEST_FAILED");
        assertThat(diagnosed.getRepairable()).isFalse();
        assertThat(diagnosed.getStatus()).isEqualTo("FAILED");
        assertThat(jobs.findByRepairOfOrderByIdAsc(failed.getId())).isEmpty();
        assertThat(Files.exists(verifyCalls)).isFalse();
    }
}
