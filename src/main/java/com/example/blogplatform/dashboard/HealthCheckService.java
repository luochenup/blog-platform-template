package com.example.blogplatform.dashboard;

import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.content.ArticleModels;
import com.example.blogplatform.content.ArticleService;
import com.example.blogplatform.content.MomentModels;
import com.example.blogplatform.content.MomentService;
import com.example.blogplatform.images.ImageModels;
import com.example.blogplatform.images.ImageService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "内容体检": actionable content quality and release-readiness checks. Warnings
 * never block publishing; they highlight things worth fixing before release.
 */
@Service
public class HealthCheckService {

    private static final String IMAGE_EXTENSIONS = "(?:png|jpe?g|gif|webp|avif|svg|ico)";

    private final ArticleService articles;
    private final MomentService moments;
    private final ImageService images;
    private final GitService git;
    private final WorkspaceService workspace;
    private final com.example.blogplatform.config.PlatformProperties properties;

    public HealthCheckService(ArticleService articles, MomentService moments, ImageService images, GitService git,
                              WorkspaceService workspace, com.example.blogplatform.config.PlatformProperties properties) {
        this.articles = articles;
        this.moments = moments;
        this.images = images;
        this.git = git;
        this.workspace = workspace;
        this.properties = properties;
    }

    private Pattern localImageRef() {
        String base = properties.getImageBaseUrl() == null ? "" : properties.getImageBaseUrl().strip();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.endsWith("/images")) base = base.substring(0, base.length() - "/images".length());
        String configuredImages = base.isBlank() ? "" : Pattern.quote(base + "/images/") + "|";
        String configuredRoot = base.isBlank() ? "" : Pattern.quote(base + "/") + "|";
        return Pattern.compile("(?:" + configuredImages + configuredRoot
                + "/images/|/)([^\\s)\"'<>]+\\." + IMAGE_EXTENSIONS + ")", Pattern.CASE_INSENSITIVE);
    }

    public record Issue(String severity, String code, String title, String message,
                        String articleId, String imagePath, String momentId) {
        public Issue(String severity, String code, String title, String message,
                     String articleId, String imagePath) {
            this(severity, code, title, message, articleId, imagePath, null);
        }
    }

    public record HealthStats(int articles, int drafts, int moments, int images, int referencesChecked,
                              int missingReferences, int unusedImages, int pendingChanges,
                              int warnings, int errors) {
    }

    public record UnusedImage(String path, String url, long sizeBytes) {
    }

    public record HealthReport(Instant generatedAt, HealthStats stats, List<Issue> issues,
                               List<UnusedImage> unusedImages) {
    }

    public HealthReport report() {
        GitService.Snapshot snapshot = git.snapshot();
        Map<String, GitService.GitChange> statusChanges = snapshot.changesByPath();
        List<ArticleModels.ArticleDetail> published = articles.details("published", statusChanges);
        List<ArticleModels.ArticleDetail> drafts = articles.details("draft", statusChanges).stream()
                .filter(a -> "local".equals(a.origin())).toList();
        // One local scan: no remote image fetch, no dimension probing, no per-page rescan.
        ImageService.ImageScan imageScan = images.scanLocal(false);
        List<ImageModels.ImageItem> allImages = imageScan.items();
        Set<String> imagePathSet = new LinkedHashSet<>(imageScan.paths());
        List<Issue> issues = new ArrayList<>();
        int missingReferences = 0;
        int referencesChecked = 0;

        Map<String, Integer> titleCounts = new HashMap<>();
        for (ArticleModels.ArticleDetail a : published) {
            titleCounts.merge(a.title().strip(), 1, Integer::sum);
        }

        List<ArticleModels.ArticleDetail> inspectable = new ArrayList<>(published);
        inspectable.addAll(drafts);
        for (ArticleModels.ArticleDetail detail : inspectable) {
            if (detail.description() != null
                    && detail.description().startsWith(ArticleService.BROKEN_DESCRIPTION_PREFIX)) {
                issues.add(new Issue("ERROR", "ARTICLE_UNREADABLE", "文章无法读取",
                        "《" + detail.title() + "》文件解析失败，请打开编辑检查 front matter。", detail.id(), null));
                continue;
            }
            boolean draft = "DRAFT".equals(detail.status());
            String label = "《" + detail.title() + "》";
            if (detail.body() == null || detail.body().isBlank()) {
                issues.add(new Issue("WARNING", "EMPTY_BODY", "正文为空",
                        label + "还没有正文内容。", detail.id(), null));
            }
            if (detail.description() == null || detail.description().isBlank()) {
                issues.add(new Issue("WARNING", "MISSING_DESCRIPTION", "缺少文章摘要",
                        label + "没有填写 description，列表和分享卡片会缺少简介。", detail.id(), null));
            }
            if (detail.date() == null || detail.date().isBlank()) {
                issues.add(new Issue("WARNING", "MISSING_DATE", "缺少发布日期",
                        label + "没有填写 date，归档和排序可能不准确。", detail.id(), null));
            }
            if (detail.image() == null || detail.image().isBlank()) {
                issues.add(new Issue("INFO", "MISSING_COVER", "未设置封面图",
                        label + "没有设置封面 image，首页和列表将使用默认样式。", detail.id(), null));
            }
            if (!draft && titleCounts.getOrDefault(detail.title().strip(), 0) > 1) {
                issues.add(new Issue("WARNING", "DUPLICATE_TITLE", "标题重复",
                        "已有多篇文章使用标题" + label + "，建议区分以便读者识别。", detail.id(), null));
            }
            if (detail.tags() == null || detail.tags().isEmpty()) {
                issues.add(new Issue("INFO", "MISSING_TAGS", "未设置标签",
                        label + "没有标签，可能影响站内筛选。", detail.id(), null));
            }
            if (draft) {
                issues.add(new Issue("INFO", "DRAFT_PENDING", "草稿尚未发布",
                        label + "仍在草稿箱，发布到文章库并上线后读者才能看到。", detail.id(), null));
            }
            if (!draft && detail.needsPublish()) {
                issues.add(new Issue("INFO", "CHANGE_PENDING", "改动等待发布",
                        label + "有尚未上线的修改，请到发布中心发布。", detail.id(), null));
            }
            // Validate local image references in the Markdown body.
            Set<String> refs = new LinkedHashSet<>();
            Matcher matcher = localImageRef().matcher(detail.body() == null ? "" : detail.body());
            while (matcher.find()) {
                String path = matcher.group(1);
                if (path.startsWith("img/") || path.startsWith("__images/")) {
                    continue; // site assets / dev-only preview paths
                }
                if (path.startsWith("images/")) {
                    path = path.substring(7);
                }
                refs.add(path);
            }
            for (String ref : refs) {
                referencesChecked++;
                if (!imagePathSet.contains(ref)) {
                    missingReferences++;
                    issues.add(new Issue("ERROR", "MISSING_IMAGE", "引用的图片不存在",
                            label + "引用了图床中不存在的图片：" + ref, detail.id(), ref));
                }
            }
        }
        // 说说 / 生活手记（content/novel）
        List<MomentModels.Moment> momentItems = moments.all("date_desc", statusChanges);
        for (MomentModels.Moment moment : momentItems) {
            String label = "说说《" + momentLabel(moment) + "》";
            if (moment.content() == null || moment.content().isBlank()) {
                issues.add(new Issue("WARNING", "EMPTY_MOMENT", "说说内容为空",
                        label + "还没有填写内容。", null, null, moment.id()));
            }
            if (moment.date() == null || moment.date().isBlank()) {
                issues.add(new Issue("WARNING", "MOMENT_MISSING_DATE", "说说缺少日期",
                        label + "没有填写 date，时间线与排序可能不准确。", null, null, moment.id()));
            }
            if (moment.needsPublish()) {
                issues.add(new Issue("INFO", "MOMENT_CHANGE_PENDING", "说说改动等待发布",
                        label + "有尚未上线的修改，请到发布中心发布。", null, null, moment.id()));
            }
            Set<String> momentRefs = new LinkedHashSet<>();
            for (String source : new String[]{moment.content(), moment.image(), String.join(" ", moment.videoPosters())}) {
                Matcher matcher = localImageRef().matcher(source == null ? "" : source);
                while (matcher.find()) {
                    String path = matcher.group(1);
                    if (path.startsWith("img/") || path.startsWith("__images/")) {
                        continue;
                    }
                    if (path.startsWith("images/")) {
                        path = path.substring(7);
                    }
                    momentRefs.add(path);
                }
            }
            for (String ref : momentRefs) {
                referencesChecked++;
                if (!imagePathSet.contains(ref)) {
                    missingReferences++;
                    issues.add(new Issue("ERROR", "MISSING_IMAGE", "引用的图片不存在",
                            label + "引用了图床中不存在的图片：" + ref, null, ref, moment.id()));
                }
            }
        }

        // Unused images and pending changes.
        List<UnusedImage> unused = allImages.stream().filter(ImageModels.ImageItem::unused)
                .sorted(Comparator.comparingLong(ImageModels.ImageItem::sizeBytes).reversed())
                .map(i -> new UnusedImage(i.path(), i.url(), i.sizeBytes())).toList();
        if (!unused.isEmpty()) {
            long bytes = unused.stream().mapToLong(UnusedImage::sizeBytes).sum();
            issues.add(new Issue("INFO", "UNUSED_IMAGES", "图床存在未引用图片",
                    "有 " + unused.size() + " 张图片没有被文章或配置引用，共 " + formatBytes(bytes)
                            + "，可在图床中筛选“未被引用”后清理。", null, null));
        }
        List<GitService.GitChange> changes = snapshot.changes();
        if (!changes.isEmpty()) {
            issues.add(new Issue("INFO", "PENDING_CHANGES", "有改动等待发布",
                    "工作区有 " + changes.size() + " 个待发布变更，发布中心上线后读者才能看到。", null, null));
        }
        String branch = snapshot.branch();
        String expectedBranch = git.configuredBranch();
        if (!branch.isBlank() && !expectedBranch.equals(branch)) {
            issues.add(new Issue("WARNING", "NOT_CONFIGURED_BRANCH", "当前不在发布分支",
                    "当前分支是 " + branch + "，配置的发布分支是 " + expectedBranch + "，请先切换分支。", null, null));
        }
        if (!snapshot.repository()) {
            issues.add(new Issue("ERROR", "NOT_A_GIT_REPO", "工作区不是 Git 仓库",
                    "无法检测待发布变更，也无法使用 deploy.sh 发布。", null, null));
        }

        int errors = (int) issues.stream().filter(i -> "ERROR".equals(i.severity())).count();
        int warnings = (int) issues.stream().filter(i -> "WARNING".equals(i.severity())).count();
        HealthStats stats = new HealthStats(published.size(), drafts.size(), momentItems.size(), allImages.size(),
                referencesChecked, missingReferences, unused.size(), changes.size(), warnings, errors);
        return new HealthReport(Instant.now(), stats, issues, unused);
    }

    private static String momentLabel(MomentModels.Moment moment) {
        String title = moment.title() == null ? "" : moment.title().strip();
        if (!title.isEmpty()) {
            return title.length() > 20 ? title.substring(0, 20) + "…" : title;
        }
        String content = moment.content() == null ? "" : moment.content().strip();
        return content.length() > 20 ? content.substring(0, 20) + "…" : (content.isEmpty() ? moment.id() : content);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
    }
}
