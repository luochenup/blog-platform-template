package com.example.blogplatform.dashboard;

import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.auth.AdminAccountService;
import com.example.blogplatform.common.PageResponse;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.content.ArticleModels;
import com.example.blogplatform.content.ArticleService;
import com.example.blogplatform.content.MomentModels;
import com.example.blogplatform.content.MomentService;
import com.example.blogplatform.images.ImageModels;
import com.example.blogplatform.images.ImageService;
import com.example.blogplatform.publish.PublishModels;
import com.example.blogplatform.publish.PublishService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class DashboardController {

    private final ArticleService articles;
    private final MomentService moments;
    private final ImageService images;
    private final PublishService publish;
    private final HealthCheckService health;
    private final AuditService audit;
    private final GitService git;
    private final WorkspaceService workspace;
    private final PlatformProperties properties;
    private final AdminAccountService accounts;
    private final Instant startedAt = Instant.now();

    @Value("${info.app.version:1.0.0}")
    private String version;

    public DashboardController(ArticleService articles, MomentService moments, ImageService images, PublishService publish,
                               HealthCheckService health, AuditService audit, GitService git,
                               WorkspaceService workspace, PlatformProperties properties,
                               AdminAccountService accounts) {
        this.articles = articles;
        this.moments = moments;
        this.images = images;
        this.publish = publish;
        this.health = health;
        this.audit = audit;
        this.git = git;
        this.workspace = workspace;
        this.properties = properties;
        this.accounts = accounts;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", "blog-platform", "time", Instant.now().toString());
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        GitService.Snapshot snapshot = git.snapshot();
        Map<String, GitService.GitChange> statusChanges = snapshot.changesByPath();
        List<ArticleModels.ArticleSummary> all = articles.list("all", null, null, "updated_desc", statusChanges);
        List<ArticleModels.ArticleSummary> published = all.stream().filter(a -> "PUBLISHED".equals(a.status())).toList();
        List<ArticleModels.ArticleSummary> drafts = all.stream().filter(a -> "DRAFT".equals(a.status())).toList();
        ImageModels.ImageStats imageStats = images.stats();
        PublishModels.PendingChanges pending = publish.pendingChanges(snapshot.changes(), git.unpushedCommits(20));
        List<ArticleModels.ArticleSummary> recentArticles = all.stream().limit(5).toList();
        List<MomentModels.Moment> allMoments = moments.all("date_desc", statusChanges);
        List<MomentModels.Moment> recentMoments = allMoments.stream().limit(5).toList();

        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> workspaceInfo = new LinkedHashMap<>();
        workspaceInfo.put("path", workspace.root().toString());
        workspaceInfo.put("branch", snapshot.branch());
        workspaceInfo.put("commit", snapshot.commit());
        workspaceInfo.put("commitShort", snapshot.shortCommit());
        workspaceInfo.put("isRepo", snapshot.repository());
        workspaceInfo.put("siteUrl", properties.getSiteUrl());
        workspaceInfo.put("imageBaseUrl", properties.getImageBaseUrl());
        workspaceInfo.put("deployEnabled", properties.getDeploy().isEnabled());
        result.put("workspace", workspaceInfo);

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("published", published.size());
        counts.put("drafts", drafts.size());
        counts.put("totalArticles", all.size());
        counts.put("images", imageStats.total());
        counts.put("imageBytes", imageStats.totalBytes());
        counts.put("unusedImages", imageStats.unused());
        counts.put("unusedImageBytes", imageStats.unusedBytes());
        counts.put("pendingFiles", pending.total());
        counts.put("moments", allMoments.size());
        result.put("counts", counts);
        result.put("recentArticles", recentArticles);
        result.put("recentMoments", recentMoments);
        result.put("recentJobs", publish.recent(5));
        result.put("pending", pending);
        result.put("categories", articles.taxonomy(all).categories());
        result.put("lastSuccessJob", publish.lastSuccess());
        result.put("generatedAt", Instant.now());
        return result;
    }

    @GetMapping("/healthcheck")
    public HealthCheckService.HealthReport healthcheck() {
        return health.report();
    }

    @GetMapping("/audit")
    public PageResponse<AuditService.AuditItem> audit(@RequestParam(defaultValue = "1") int page,
                                                      @RequestParam(defaultValue = "20") int size) {
        return audit.list(page, size);
    }

    @GetMapping("/system/info")
    public Map<String, Object> systemInfo() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version", version);
        result.put("startedAt", startedAt);
        result.put("uptimeSeconds", Duration.between(startedAt, Instant.now()).getSeconds());
        Map<String, Object> ws = new LinkedHashMap<>();
        ws.put("root", workspace.root().toString());
        ws.put("dataDir", workspace.dataDir().toString());
        ws.put("branch", git.branch());
        ws.put("commit", git.currentCommit());
        ws.put("commitShort", git.shortCommit());
        result.put("workspace", ws);
        result.put("siteUrl", properties.getSiteUrl());
        result.put("imageBaseUrl", properties.getImageBaseUrl());
        Map<String, Object> deploy = new LinkedHashMap<>();
        deploy.put("mode", properties.getDeploy().getMode());
        deploy.put("enabled", properties.getDeploy().isEnabled());
        deploy.put("publishCommand", properties.getDeploy().getPublishCommand());
        deploy.put("fastPublishCommand", properties.getDeploy().getFastPublishCommand());
        deploy.put("dryRunCommand", properties.getDeploy().getDryRunCommand());
        deploy.put("verifyCommand", properties.getDeploy().getVerifyCommand());
        deploy.put("timeoutMinutes", properties.getDeploy().getTimeoutMinutes());
        result.put("deploy", deploy);
        Map<String, Object> admin = new LinkedHashMap<>();
        var account = accounts.get();
        admin.put("username", account.getUsername());
        admin.put("displayName", account.getDisplayName());
        admin.put("passwordSource", account.getPasswordSource());
        result.put("admin", admin);
        Map<String, Object> runtime = new LinkedHashMap<>();
        runtime.put("javaVersion", System.getProperty("java.version"));
        runtime.put("javaVendor", System.getProperty("java.vendor"));
        runtime.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        runtime.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        runtime.put("maxMemoryBytes", Runtime.getRuntime().maxMemory());
        runtime.put("pid", ManagementFactory.getRuntimeMXBean().getPid());
        result.put("runtime", runtime);
        Map<String, Object> docs = new LinkedHashMap<>();
        docs.put("swagger", "/swagger-ui.html");
        docs.put("api", "/v3/api-docs");
        result.put("docs", docs);
        return result;
    }
}
