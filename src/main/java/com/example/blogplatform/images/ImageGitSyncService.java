package com.example.blogplatform.images;

import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Synchronizes the independently versioned image-host repository (usually {@code blog/images}).
 *
 * <p>Only the image touched by the platform is committed. Unrelated dirty files in the image
 * repository are deliberately left untouched.</p>
 */
@Service
public class ImageGitSyncService {

    private static final Logger log = LoggerFactory.getLogger(ImageGitSyncService.class);

    private static final String DEFAULT_BRANCH = "main";
    private static final String DEFAULT_REMOTE = "origin";
    private static final String DEFAULT_AUTHOR_NAME = "Blog Platform";
    private static final String DEFAULT_AUTHOR_EMAIL = "blog-platform@example.invalid";
    private static final Duration DEFAULT_PULL_INTERVAL = Duration.ofSeconds(30);
    private static final int FETCH_TIMEOUT_SECONDS = 30;
    private static final int PUSH_TIMEOUT_SECONDS = 30;
    private static final int LOCAL_TIMEOUT_SECONDS = 15;
    private static final Duration ENABLED_CACHE_TTL = Duration.ofSeconds(5);
    private static final Duration STATUS_CACHE_TTL = Duration.ofSeconds(2);

    private final WorkspaceService workspace;
    private final PlatformProperties properties;
    private final Duration pullInterval;
    private final Object syncLock = new Object();

    private volatile Instant lastPullAttempt = Instant.EPOCH;
    private volatile EnabledCache enabledCache;
    private volatile StatusCache statusCache;

    public record SyncResult(boolean synced, String message, String commit) {
        public static SyncResult success(String message, String commit) {
            return new SyncResult(true, message, commit);
        }

        public static SyncResult failure(String message, String commit) {
            return new SyncResult(false, message, commit);
        }
    }

    private record GitResult(int exitCode, String stdout, String stderr) {
        boolean ok() {
            return exitCode == 0;
        }
    }

    private record Operation(boolean ok, String message) {
        static Operation success() {
            return new Operation(true, "");
        }

        static Operation failure(String message) {
            return new Operation(false, message);
        }
    }

    private record EnabledCache(boolean enabled, Instant expiresAt) {
        boolean valid(Instant now) {
            return now.isBefore(expiresAt);
        }
    }

    private record StatusCache(Map<String, String> statuses, Instant expiresAt) {
        boolean valid(Instant now) {
            return now.isBefore(expiresAt);
        }
    }

    @Autowired
    public ImageGitSyncService(WorkspaceService workspace, PlatformProperties properties) {
        this(workspace, properties, DEFAULT_PULL_INTERVAL);
    }

    ImageGitSyncService(WorkspaceService workspace) {
        this(workspace, testProperties(), DEFAULT_PULL_INTERVAL);
    }

    ImageGitSyncService(WorkspaceService workspace, Duration pullInterval) {
        this(workspace, testProperties(), pullInterval);
    }

    private static PlatformProperties testProperties() {
        PlatformProperties properties = new PlatformProperties();
        properties.getGit().setImageSyncEnabled(true);
        return properties;
    }

    ImageGitSyncService(WorkspaceService workspace, PlatformProperties properties, Duration pullInterval) {
        this.workspace = workspace;
        this.properties = properties == null ? new PlatformProperties() : properties;
        this.pullInterval = pullInterval == null || pullInterval.isNegative() ? Duration.ZERO : pullInterval;
    }

    /** True only when {@code images/} itself is a Git repository. Outer blog consumers stay unaffected. */
    public boolean isEnabled() {
        Instant now = Instant.now();
        EnabledCache cached = enabledCache;
        if (cached != null && cached.valid(now)) {
            return cached.enabled();
        }
        boolean enabled = detectEnabled();
        enabledCache = new EnabledCache(enabled, Instant.now().plus(ENABLED_CACHE_TTL));
        return enabled;
    }

    private boolean detectEnabled() {
        if (!properties.getGit().isImageSyncEnabled()) {
            return false;
        }
        if (!hasNestedRepository()) {
            return false;
        }
        GitResult result = run(5, "rev-parse", "--is-inside-work-tree");
        return result.ok() && "true".equals(result.stdout().strip());
    }

    /** Fetches and fast-forwards the image host at most once per throttle interval. */
    public void pullIfNeeded() {
        if (!isEnabled()) {
            return;
        }
        Instant now = Instant.now();
        Instant previous = lastPullAttempt;
        if (previous != null && Duration.between(previous, now).compareTo(pullInterval) < 0) {
            return;
        }
        synchronized (syncLock) {
            now = Instant.now();
            previous = lastPullAttempt;
            if (previous != null && Duration.between(previous, now).compareTo(pullInterval) < 0) {
                return;
            }
            lastPullAttempt = now;
            Operation pull = fetchAndFastForward();
            invalidateStatusCache();
            if (!pull.ok()) {
                log.warn("Image repository pull skipped: {}", pull.message());
            }
        }
    }

    /** Statuses keyed by paths relative to {@code images/}. */
    public Map<String, String> statusByPath() {
        Instant now = Instant.now();
        StatusCache cached = statusCache;
        if (cached != null && cached.valid(now)) {
            return cached.statuses();
        }
        if (!isEnabled()) {
            Map<String, String> empty = Map.of();
            statusCache = new StatusCache(empty, Instant.now().plus(STATUS_CACHE_TTL));
            return empty;
        }
        GitResult result = run(LOCAL_TIMEOUT_SECONDS, "status", "--porcelain=v1", "-z", "--untracked-files=all");
        if (!result.ok()) {
            log.warn("Image repository status failed: {}", summarize(result));
            return Map.of();
        }
        Map<String, String> statuses = new LinkedHashMap<>();
        String[] entries = result.stdout().split("\0", -1);
        for (int i = 0; i < entries.length; i++) {
            String entry = entries[i];
            if (entry.length() < 4) {
                continue;
            }
            String xy = entry.substring(0, 2);
            String path = entry.substring(3);
            if (xy.indexOf('R') >= 0 || xy.indexOf('C') >= 0) {
                // In -z output, rename/copy entries carry the previous path as the next field.
                i++;
            }
            String status = xy.equals("??") ? "??" : xy.strip();
            if (!status.isEmpty()) {
                statuses.put(path, status);
            }
        }
        Map<String, String> snapshot = Map.copyOf(statuses);
        statusCache = new StatusCache(snapshot, Instant.now().plus(STATUS_CACHE_TTL));
        return snapshot;
    }

    /**
     * Commits only {@code relativePath} and pushes it to the configured remote branch.
     *
     * @param relativePath path relative to the {@code images/} repository root
     * @param message commit message
     */
    public SyncResult sync(String relativePath, String message) {
        final String path;
        try {
            path = normalizePath(relativePath);
        } catch (IllegalArgumentException e) {
            return SyncResult.failure(e.getMessage(), null);
        }

        synchronized (syncLock) {
            if (!isEnabled()) {
                return SyncResult.failure("未检测到独立图床 Git 仓库，未同步 GitHub", null);
            }

            Operation pull = fetchAndFastForward();
            lastPullAttempt = Instant.now();
            invalidateStatusCache();
            if (!pull.ok()) {
                return SyncResult.failure(pull.message(), currentHead());
            }

            Path target = workspace.imagesDir().resolve(path).normalize();
            boolean exists = Files.isRegularFile(target);
            GitResult status = run(LOCAL_TIMEOUT_SECONDS, "status", "--porcelain=v1", "--untracked-files=all", "--", path);
            if (!status.ok()) {
                return SyncResult.failure("读取图床 Git 状态失败：" + summarize(status), currentHead());
            }

            String statusText = status.stdout();
            if (statusText.isBlank()) {
                boolean inHead = isInHead(path);
                if (inHead != exists) {
                    String reason = exists
                            ? "图片文件存在但未被 Git 跟踪，可能被 .gitignore 忽略"
                            : "删除尚未进入 Git 记录，无法完成图床同步";
                    return SyncResult.failure(reason, currentHead());
                }
                if (hasUnpushedCommits()) {
                    Operation push = pushWithRetry();
                    if (!push.ok()) {
                        return SyncResult.failure(push.message(), currentHead());
                    }
                    return SyncResult.success("已推送图床仓库中尚未同步的提交，部署平台将自动部署",
                            currentHead());
                }
                return SyncResult.success(exists ? "图床已同步，无需重复提交" : "图床删除已同步", currentHead());
            }

            if (statusText.startsWith("??")) {
                GitResult intent = run(LOCAL_TIMEOUT_SECONDS, "add", "--intent-to-add", "--", path);
                if (!intent.ok()) {
                    return SyncResult.failure("登记新图片失败：" + summarize(intent), currentHead());
                }
            }

            String safeMessage = sanitizeCommitMessage(message, path);
            GitResult commit = run(FETCH_TIMEOUT_SECONDS,
                    "-c", "user.name=" + authorName(),
                    "-c", "user.email=" + authorEmail(),
                    "commit", "--only", "-m", safeMessage, "--", path);
            if (!commit.ok()) {
                return SyncResult.failure("提交图床变更失败：" + summarize(commit), currentHead());
            }

            boolean committedExists = isInHead(path);
            if (committedExists != exists) {
                return SyncResult.failure("图床提交校验失败，目标文件状态不一致", currentHead());
            }
            GitResult changed = run(LOCAL_TIMEOUT_SECONDS, "diff-tree", "--root", "--no-commit-id",
                    "--name-only", "-r", "-z", "HEAD");
            if (!changed.ok()) {
                return SyncResult.failure("校验图床提交范围失败：" + summarize(changed), currentHead());
            }
            List<String> committedPaths = Arrays.stream(changed.stdout().split("\0"))
                    .filter(value -> !value.isBlank())
                    .toList();
            if (committedPaths.size() != 1 || !path.equals(committedPaths.get(0))) {
                return SyncResult.failure("图床提交包含额外文件，已停止推送", currentHead());
            }

            Operation push = pushWithRetry();
            if (!push.ok()) {
                invalidateStatusCache();
                return SyncResult.failure(push.message(), currentHead());
            }
            invalidateStatusCache();
            return SyncResult.success("已同步到 GitHub 图床，部署平台将自动部署", currentHead());
        }
    }

    /**
     * Commits and pushes a two-path rename without touching unrelated dirty
     * or staged files. A failed pull leaves the local rename uncommitted, and
     * a failed push leaves the local commit intact for a later retry.
     */
    public SyncResult syncRename(String oldPath, String newPath, String message) {
        final String oldRelative;
        final String newRelative;
        try {
            oldRelative = normalizePath(oldPath);
            newRelative = normalizePath(newPath);
            if (oldRelative.equals(newRelative)) {
                return SyncResult.success("图片名称未变化", currentHead());
            }
        } catch (IllegalArgumentException e) {
            return SyncResult.failure(e.getMessage(), null);
        }

        synchronized (syncLock) {
            if (!isEnabled()) {
                return SyncResult.failure("未检测到独立图床 Git 仓库，未同步 GitHub", null);
            }
            Operation pull = fetchAndFastForward();
            lastPullAttempt = Instant.now();
            invalidateStatusCache();
            if (!pull.ok()) {
                return SyncResult.failure(pull.message(), currentHead());
            }

            Path oldFile = workspace.imagesDir().resolve(oldRelative).normalize();
            Path newFile = workspace.imagesDir().resolve(newRelative).normalize();
            if (!Files.isRegularFile(newFile)) {
                return SyncResult.failure("图床文件改名状态不一致，未提交", currentHead());
            }
            if (Files.exists(oldFile)) {
                boolean samePhysicalFile;
                try {
                    samePhysicalFile = Files.isSameFile(oldFile, newFile);
                } catch (IOException e) {
                    samePhysicalFile = false;
                }
                if (!samePhysicalFile) {
                    return SyncResult.failure("图床文件改名状态不一致，未提交", currentHead());
                }
            }

            boolean oldInHead = isInHead(oldRelative);
            String safeMessage = sanitizeCommitMessage(
                    message == null || message.isBlank()
                            ? "重命名图床图片：" + oldRelative + " → " + newRelative
                            : message,
                    oldRelative);

            // Build the commit from a temporary index containing only old/new. This keeps
            // unrelated staged changes intact and also handles case-only renames, which
            // `git commit --only` cannot express reliably on case-insensitive filesystems.
            Path tempIndexDir = null;
            try {
                tempIndexDir = Files.createTempDirectory("blog-platform-image-rename-");
                Map<String, String> tempIndexEnv = Map.of(
                        "GIT_INDEX_FILE", tempIndexDir.resolve("index").toString());
                GitResult readTree = run(LOCAL_TIMEOUT_SECONDS, tempIndexEnv, "read-tree", "HEAD");
                if (!readTree.ok()) {
                    return SyncResult.failure("准备图床改名提交失败：" + summarize(readTree), currentHead());
                }
                if (oldInHead) {
                    GitResult removeOld = run(LOCAL_TIMEOUT_SECONDS, tempIndexEnv,
                            "-c", "core.ignorecase=false",
                            "update-index", "--force-remove", "--", oldRelative);
                    if (!removeOld.ok()) {
                        return SyncResult.failure("登记图床旧文件名失败：" + summarize(removeOld), currentHead());
                    }
                }
                GitResult addNew = run(LOCAL_TIMEOUT_SECONDS, tempIndexEnv,
                        "-c", "core.ignorecase=false",
                        "add", "--", newRelative);
                if (!addNew.ok()) {
                    return SyncResult.failure("登记改名后的新图片失败：" + summarize(addNew), currentHead());
                }
                GitResult commit = run(FETCH_TIMEOUT_SECONDS, tempIndexEnv,
                        "-c", "user.name=" + authorName(),
                        "-c", "user.email=" + authorEmail(),
                        "commit", "-m", safeMessage);
                if (!commit.ok()) {
                    return SyncResult.failure("提交图床改名失败：" + summarize(commit), currentHead());
                }
            } catch (IOException e) {
                return SyncResult.failure("准备图床改名提交失败："
                        + (e.getMessage() == null ? "未知错误" : e.getMessage()), currentHead());
            } finally {
                deleteTempIndex(tempIndexDir);
            }
            invalidateStatusCache();

            if (isInHead(oldRelative) || !isInHead(newRelative)) {
                return SyncResult.failure("图床改名提交校验失败，HEAD 中文件状态不一致", currentHead());
            }
            GitResult changed = run(LOCAL_TIMEOUT_SECONDS, "diff-tree", "--root", "--no-commit-id",
                    "--name-only", "--no-renames", "-r", "-z", "HEAD");
            if (!changed.ok()) {
                return SyncResult.failure("校验图床改名提交范围失败：" + summarize(changed), currentHead());
            }
            List<String> committedPaths = Arrays.stream(changed.stdout().split("\0"))
                    .filter(value -> !value.isBlank())
                    .sorted()
                    .toList();
            List<String> expectedPaths = new ArrayList<>();
            if (oldInHead) {
                expectedPaths.add(oldRelative);
            }
            expectedPaths.add(newRelative);
            List<String> expected = expectedPaths.stream().sorted().toList();
            if (!committedPaths.equals(expected)) {
                return SyncResult.failure("图床改名提交包含额外文件，已停止推送", currentHead());
            }

            // Mirror the committed old/new entries into the working index without
            // disturbing any other staged changes that were present before the rename.
            GitResult clearOld = run(LOCAL_TIMEOUT_SECONDS,
                    "-c", "core.ignorecase=false",
                    "update-index", "--force-remove", "--", oldRelative);
            if (!clearOld.ok()) {
                return SyncResult.failure("更新图床 Git 索引失败：" + summarize(clearOld), currentHead());
            }
            GitResult syncNew = run(LOCAL_TIMEOUT_SECONDS,
                    "-c", "core.ignorecase=false",
                    "add", "--", newRelative);
            if (!syncNew.ok()) {
                return SyncResult.failure("更新图床 Git 索引失败：" + summarize(syncNew), currentHead());
            }

            Operation push = pushWithRetry();
            invalidateStatusCache();
            if (!push.ok()) {
                return SyncResult.failure(push.message(), currentHead());
            }
            return SyncResult.success("已同步图片改名到 GitHub 图床，部署平台将自动部署", currentHead());
        }
    }

    private void invalidateStatusCache() {
        statusCache = null;
    }

    private void deleteTempIndex(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            Files.deleteIfExists(directory.resolve("index.lock"));
            Files.deleteIfExists(directory.resolve("index"));
            Files.deleteIfExists(directory);
        } catch (IOException e) {
            log.debug("清理临时 Git 索引失败 {}：{}", directory, e.getMessage());
        }
    }

    private Operation fetchAndFastForward() {
        Operation fetch = fetch();
        if (!fetch.ok()) {
            return fetch;
        }
        GitResult merge = run(FETCH_TIMEOUT_SECONDS,
                "-c", "user.name=" + authorName(),
                "-c", "user.email=" + authorEmail(),
                "merge", "--ff-only", "--no-stat", "refs/remotes/" + remoteName() + "/" + branch());
        if (merge.ok()) {
            return Operation.success();
        }
        // Local may already contain unpushed commits while the remote advanced (for example a
        // previous push failed). Fall back to a regular merge and abort cleanly on conflicts.
        GitResult regular = run(FETCH_TIMEOUT_SECONDS,
                "-c", "user.name=" + authorName(),
                "-c", "user.email=" + authorEmail(),
                "merge", "--no-edit", "--no-stat", "refs/remotes/" + remoteName() + "/" + branch());
        if (regular.ok()) {
            return Operation.success();
        }
        run(5, "merge", "--abort");
        return Operation.failure("无法合并远程图床更新：" + summarize(regular));
    }

    private Operation fetch() {
        GitResult fetch = run(FETCH_TIMEOUT_SECONDS, "fetch", "--no-tags", remoteName(),
                "+refs/heads/" + branch() + ":refs/remotes/" + remoteName() + "/" + branch());
        if (!fetch.ok()) {
            return Operation.failure("拉取 GitHub 图床失败：" + summarize(fetch));
        }
        GitResult remote = run(5, "rev-parse", "--verify", "--quiet", "refs/remotes/" + remoteName() + "/" + branch());
        if (!remote.ok() || remote.stdout().isBlank()) {
            return Operation.failure("远程图床缺少 " + branch() + " 分支");
        }
        return Operation.success();
    }

    private Operation pushWithRetry() {
        GitResult first = run(PUSH_TIMEOUT_SECONDS, "push", remoteName(), "HEAD:refs/heads/" + branch());
        if (first.ok()) {
            return Operation.success();
        }

        Operation fetch = fetch();
        if (!fetch.ok()) {
            return Operation.failure("推送 GitHub 图床失败：" + summarize(first));
        }

        GitResult merge = run(PUSH_TIMEOUT_SECONDS,
                "-c", "user.name=" + authorName(),
                "-c", "user.email=" + authorEmail(),
                "merge", "--no-edit", "--no-stat", "refs/remotes/" + remoteName() + "/" + branch());
        if (!merge.ok()) {
            run(5, "merge", "--abort");
            return Operation.failure("推送被远程更新拒绝，且无法自动合并：" + summarize(merge));
        }

        GitResult retry = run(PUSH_TIMEOUT_SECONDS, "push", remoteName(), "HEAD:refs/heads/" + branch());
        if (!retry.ok()) {
            return Operation.failure("推送 GitHub 图床失败：" + summarize(retry));
        }
        return Operation.success();
    }

    private boolean hasUnpushedCommits() {
        GitResult result = run(5, "rev-list", "--count", "refs/remotes/" + remoteName() + "/" + branch() + "..HEAD");
        if (!result.ok()) {
            return false;
        }
        try {
            return Long.parseLong(result.stdout().strip()) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private boolean isInHead(String path) {
        return run(5, "cat-file", "-e", "HEAD:" + path).ok();
    }

    private String currentHead() {
        GitResult result = run(5, "rev-parse", "HEAD");
        return result.ok() ? result.stdout().strip() : null;
    }

    private String branch() {
        String value = properties.getGit().getImageBranch();
        return value != null && value.matches("[A-Za-z0-9._/-]+") ? value : DEFAULT_BRANCH;
    }

    private String remoteName() {
        String value = properties.getGit().getImageRemoteName();
        return value != null && value.matches("[A-Za-z0-9._-]+") ? value : DEFAULT_REMOTE;
    }

    private String authorName() {
        String value = properties.getGit().getAuthorName();
        return value == null || value.isBlank() ? DEFAULT_AUTHOR_NAME : value;
    }

    private String authorEmail() {
        String value = properties.getGit().getAuthorEmail();
        return value == null || value.isBlank() ? DEFAULT_AUTHOR_EMAIL : value;
    }

    private boolean hasNestedRepository() {
        Path git = workspace.imagesDir().resolve(".git");
        return Files.isDirectory(git) || Files.isRegularFile(git);
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("图片路径不能为空");
        }
        String normalized = path.replace('\\', '/').strip();
        if (normalized.startsWith("/")) {
            throw new IllegalArgumentException("图片路径必须是相对图床根目录的路径");
        }
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("图片路径不能为空");
        }
        for (String segment : normalized.split("/")) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("图片路径不合法");
            }
        }
        return normalized;
    }

    private static String sanitizeCommitMessage(String message, String fallbackPath) {
        String value = message == null ? "" : message.replace('\0', ' ')
                .replace('\r', ' ')
                .replace('\n', ' ')
                .strip();
        if (value.isEmpty()) {
            value = "更新图床图片：" + fallbackPath;
        }
        return value.length() > 180 ? value.substring(0, 180) : value;
    }

    private GitResult run(int timeoutSeconds, String... args) {
        return run(timeoutSeconds, Map.of(), args);
    }

    private GitResult run(int timeoutSeconds, Map<String, String> extraEnvironment, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(workspace.imagesDir().toString());
        command.addAll(Arrays.asList(args));
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectErrorStream(false);
            com.example.blogplatform.config.GitCredentials.configure(builder, workspace);
            builder.environment().putAll(extraEnvironment);
            process = builder.start();
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                return new GitResult(-1, "", "git 命令超时");
            }
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            return new GitResult(process.exitValue(), stdout, stderr);
        } catch (IOException e) {
            return new GitResult(-1, "", e.getMessage() == null ? "git 启动失败" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            return new GitResult(-1, "", "git 命令被中断");
        }
    }

    private static String summarize(GitResult result) {
        String raw = result.stderr() == null || result.stderr().isBlank() ? result.stdout() : result.stderr();
        if (raw == null) {
            raw = "";
        }
        String redacted = raw
                .replaceAll("(?i)(https?://)[^\\s/@]+@", "$1***@")
                .replaceAll("(?i)(gh[pousr]_[A-Za-z0-9_]+|github_pat_[A-Za-z0-9_]+)", "***")
                .replaceAll("\\s+", " ")
                .strip();
        if (redacted.isEmpty()) {
            return "git 退出码 " + result.exitCode();
        }
        return redacted.length() > 260 ? redacted.substring(0, 260) + "…" : redacted;
    }
}
