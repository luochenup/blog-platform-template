package com.example.blogplatform.publish;

import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.domain.PublishJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a failed publish job into a structured, evidence-backed diagnosis.
 *
 * <p>The engine never guesses silently: it reads the job log, compares local Git
 * state with the remote branch, probes the public site and only then decides
 * whether the failure is transient / already recovered at the origin, what a
 * safe repair action would be (read-only VERIFY or a new PUBLISH) and whether
 * the platform is allowed to run that repair automatically.</p>
 */
@Service
public class PublishDiagnosisService {

    private static final Logger log = LoggerFactory.getLogger(PublishDiagnosisService.class);

    private static final int LOG_TAIL_BYTES = 300 * 1024;
    private static final int SITE_ATTEMPTS = 3;
    private static final int SITE_TIMEOUT_SECONDS = 8;
    private static final long SITE_RETRY_PAUSE_MS = 1200L;
    private static final Pattern PUSHED = Pattern.compile("已推送\\s+([0-9a-f]{7,40})");
    private static final Pattern VERIFY_TARGET = Pattern.compile("正在核验\\s+\\S+\\s+版本\\s+([0-9a-f]{7,40})");
    private static final Pattern REVISION = Pattern.compile("<meta name=\"blog-revision\" content=\"([0-9a-f]{40})\"");

    public static final String ACTION_VERIFY = "VERIFY";
    public static final String ACTION_PUBLISH = "PUBLISH";

    private final WorkspaceService workspace;
    private final GitService git;
    private final PlatformProperties properties;
    private final HttpClient http;

    public PublishDiagnosisService(WorkspaceService workspace, GitService git, PlatformProperties properties) {
        this.workspace = workspace;
        this.git = git;
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** Result of probing the public site. */
    public record SiteProbe(boolean reachable, String revision, int attempts, int failures,
                            String lastError, boolean healthOk) {
    }

    // ------------------------------------------------------------------ public API

    /**
     * Diagnose a finished (FAILED) job. Safe to call repeatedly: the diagnosis is
     * derived from immutable job data plus the current repository/site state.
     */
    public PublishModels.PublishDiagnosis diagnose(PublishJob job) {
        String error = lower(job.getErrorMessage());
        String logText = readLogTail(job);
        String logLower = lower(logText);

        String head = git.currentCommit();
        String branch = git.branch();
        String remoteHead = git.remoteBranchHead(branch == null || branch.isBlank() ? git.configuredBranch() : branch);

        String pushed = lastMatch(PUSHED, logText);
        String verifyTarget = lastMatch(VERIFY_TARGET, logText);
        String target = isValidCommit(pushed) ? full(pushed)
                : isValidCommit(verifyTarget) ? full(verifyTarget) : null;
        if (target == null && remoteHead != null && remoteHead.equals(head)) {
            target = head;
        }

        int gatewayErrors = countGatewayErrors(logLower);
        int verifyRounds = countOccurrences(logText, "等待新版首页及健康接口就绪");
        boolean verifyFailedHint = logText.contains("尚未确认新版上线") || logText.contains("请检查你的部署平台")
                || verifyRounds > 0;

        boolean remoteIsTarget = target != null && remoteHead != null
                && (remoteHead.startsWith(target) || target.startsWith(remoteHead));
        boolean remoteIsHead = remoteHead != null && head != null && !head.isBlank() && remoteHead.equals(head);
        // A later publish may have advanced HEAD/origin beyond the failed job's target commit.
        // When the target is an ancestor of HEAD, the published content is already included.
        boolean targetIsAncestorOfHead = target != null && head != null && !head.isBlank()
                && !target.startsWith(head) && git.isAncestor(target, head);
        boolean targetIsAncestorOfRemote = target != null && remoteHead != null
                && !remoteHead.startsWith(target) && git.isAncestor(target, remoteHead);

        SiteProbe probe = probeSite();
        boolean siteMatchesTarget = target != null && probe.revision() != null && probe.revision().startsWith(target);
        boolean siteMatchesHead = probe.revision() != null && head != null && !head.isBlank() && probe.revision().equals(head);
        boolean targetIncludedInLive = remoteIsTarget || (remoteIsHead && targetIsAncestorOfHead)
                || targetIsAncestorOfRemote;
        boolean siteHasContent = siteMatchesTarget || siteMatchesHead
                || (probe.revision() != null && targetIsAncestorOfRemote
                    && git.isAncestor(target, probe.revision()));

        List<String> evidence = new ArrayList<>();
        if (job.getErrorMessage() != null && !job.getErrorMessage().isBlank()) {
            evidence.add("任务记录：" + job.getErrorMessage());
        }
        if (isValidCommit(pushed)) {
            evidence.add("任务日志：已推送 " + shortSha(pushed) + " 到远端发布分支");
        } else if (logText.contains("跳过构建和推送")) {
            evidence.add("任务日志：源码与发布仓库一致，脚本跳过构建和推送，直接进入线上核验");
        }
        if (verifyTarget != null) {
            evidence.add("任务日志：本次核验目标版本 " + shortSha(verifyTarget));
        }
        if (gatewayErrors > 0) {
            evidence.add("任务日志：线上核验期间出现 " + gatewayErrors + " 次网关错误（502/504/超时/连接失败），共 " + verifyRounds + " 轮复查");
        }
        if (branch != null && !branch.isBlank()) {
            evidence.add("Git：本地 " + branch + " @" + shortSha(head)
                    + (remoteHead == null ? "；远端不可达，未能读取 远端分支" : "；origin/" + branch + " @" + shortSha(remoteHead)));
        }
        if (targetIsAncestorOfHead && !remoteIsTarget) {
            evidence.add("Git：发布目标 " + shortSha(target) + " 是当前 HEAD " + shortSha(head)
                    + " 的祖先，后续发布已包含本次内容");
        }
        if (probe.revision() != null) {
            evidence.add("线上探测：首页返回 blog-revision=" + shortSha(probe.revision()) + "（第 " + probe.attempts() + " 次请求成功）");
        } else if (probe.lastError() != null) {
            evidence.add("线上探测：" + SITE_ATTEMPTS + " 次请求均未拿到版本标识（" + probe.lastError() + "）");
        }

        return classify(job, error, logText, logLower, head, remoteHead, target, pushed, verifyTarget,
                remoteIsTarget, remoteIsHead, targetIsAncestorOfHead, targetIncludedInLive, siteHasContent,
                siteMatchesTarget, siteMatchesHead, gatewayErrors, verifyRounds, verifyFailedHint, probe, evidence);
    }

    private PublishModels.PublishDiagnosis classify(PublishJob job, String error, String logText, String logLower,
                                                    String head, String remoteHead, String target,
                                                    String pushed, String verifyTarget,
                                                    boolean remoteIsTarget, boolean remoteIsHead,
                                                    boolean targetIsAncestorOfHead, boolean targetIncludedInLive,
                                                    boolean siteHasContent,
                                                    boolean siteMatchesTarget, boolean siteMatchesHead,
                                                    int gatewayErrors, int verifyRounds, boolean verifyFailedHint,
                                                    SiteProbe probe, List<String> evidence) {
        String type = job.getType() == null ? "PUBLISH" : job.getType();

        // 1) Platform restarted / process was killed while the job was still running.
        boolean interrupted = error.contains("重启") || error.contains("任务已中断") || error.contains("任务被中断")
                || error.contains("服务重启");
        if (interrupted) {
            if (target != null && targetIncludedInLive) {
                String detail;
                String title;
                if (siteHasContent) {
                    title = targetIsAncestorOfHead && !remoteIsTarget
                            ? "平台重启中断了任务，但线上已包含本次发布内容"
                            : "平台重启中断了任务，但新版其实已经上线";
                    detail = "任务在线上核验完成前被平台重启打断，记录被回写为「失败」。日志显示本次版本已推送到远端，"
                            + (targetIsAncestorOfHead && !remoteIsTarget
                                ? "之后远端又有了更新的发布（现在的版本 " + shortSha(probe.revision()) + " 已包含本次内容），"
                                : "线上首页当前返回的版本也与本次发布一致，")
                            + "因此无需重新构建或重复推送。"
                            + "自动修复只会执行只读线上核验，把这次发布补记为成功。";
                } else {
                    if (targetIsAncestorOfHead && !remoteIsTarget) {
                        title = "平台重启中断了任务，远端已有更新提交";
                        detail = "任务在线上核验完成前被平台重启打断，记录被回写为「失败」。本次发布目标 "
                                + shortSha(target) + " 已包含在当前 HEAD " + shortSha(head) + " 中；"
                                + "本次线上探测受网关波动影响未拿到版本号。自动修复会只读核验当前远端版本，"
                                + "不会重新构建或再次推送。";
                    } else {
                        title = "平台重启中断了任务，需重新核验已推送版本";
                        detail = "任务在线上核验完成前被平台重启打断，记录被回写为「失败」。本次提交已经成功推送到远端发布分支，"
                                + "但线上首页尚未返回该版本（可能是网关波动或部署仍在进行）。"
                                + "自动修复会执行只读线上核验，不会重新构建或再次推送。";
                    }
                }
                return diag("INTERRUPTED_RESTART", title, detail, evidence, true, ACTION_VERIFY);
            }
            if (remoteIsHead) {
                return diag("INTERRUPTED_RESTART", "平台重启中断了任务，需重新核验线上版本",
                        "平台重启时任务尚未完成，日志中没有找到已推送记录；但远端发布分支与本地 HEAD 一致（"
                                + shortSha(head) + "），自动修复会执行只读线上核验确认当前线上版本。",
                        evidence, true, ACTION_VERIFY);
            }
            String detail = "任务在执行期间被平台重启打断。尚未确认本次提交是否已推送到远端，"
                    + "自动修复不会在缺少确认的情况下推送；请核对改动后手动点击「重新发布」或「一键修复」。";
            return diag("INTERRUPTED_RESTART", "平台重启中断了任务，需重新发布", detail, evidence,
                    true, ACTION_PUBLISH);
        }

        // 2) Verification stage failed / timed out, usually because the CDN gateway is flaky.
        boolean verifyStage = verifyFailedHint || error.contains("尚未确认新版上线") || error.contains("发布超时");
        if (verifyStage && target != null) {
            if (siteHasContent) {
                String detail = "发布脚本已成功推送 " + shortSha(target) + "，但线上核验阶段未能走完。"
                        + (gatewayErrors > 0 ? "日志中有 " + gatewayErrors + " 次网关错误（502/504/超时）。" : "")
                        + "当前线上首页实际返回的版本已经是 " + shortSha(probe.revision())
                        + (targetIsAncestorOfHead && !remoteIsTarget ? "（已包含本次内容）" : "")
                        + "，因此无需重复构建或推送，"
                        + "自动修复会重新执行只读核验并补记成功。";
                return diag("VERIFY_INCOMPLETE", "新版已上线，仅线上核验未完成", detail, evidence, true, ACTION_VERIFY);
            }
            boolean canVerify = targetIncludedInLive;
            if (canVerify) {
                return diag("VERIFY_INCOMPLETE", "线上核验暂未通过，可自动复查",
                        "发布脚本报告尚未确认新版上线。"
                                + (gatewayErrors > 0 ? "日志检测到 " + gatewayErrors + " 次网关错误（502/504/超时）。" : "")
                                + (probe.lastError() != null ? "最近一次探测：" + probe.lastError() + "。" : "")
                                + "提交 " + shortSha(target) + " 已在远端发布分支，自动修复会执行只读线上核验，不会再次推送。",
                        evidence, true, ACTION_VERIFY);
            }
            return diag("VERIFY_INCOMPLETE", "线上核验未通过，需确认远端版本后重试",
                    "发布脚本未确认新版本上线，且远端分支与本地提交不一致，需要重新发布确认。",
                    evidence, true, ACTION_PUBLISH);
        }

        // 3) Repository changed while the isolated build was running.
        if (error.contains("构建期间") || logLower.contains("构建期间本地提交或暂存区已变化")) {
            return diag("WORKSPACE_CHANGED", "构建期间工作区发生变化，脚本已主动中止",
                    "deploy.sh 在推送前发现本地提交、暂存区或远端分支在构建期间发生变化，"
                            + "为避免发布不一致的源码快照而中止。请确认当前改动已保存，然后重新发布。",
                    evidence, true, ACTION_PUBLISH);
        }

        // 3b) Fast mode only accepts content changes; code/config changes need the full build.
        if (logText.contains("快速发布仅支持文章、说说和图片等内容改动")) {
            return diag("FAST_CONTENT_ONLY", "快速发布仅支持内容改动",
                    "快速发布跳过了本地生产构建，因此只允许文章、说说与图片等内容改动。"
                            + "检测到代码或配置改动时，请使用「正式发布上线」，先完成本地完整构建校验。",
                    evidence, false, null);
        }

        // 4) Environment / branch problems that need a human decision.
        if (logText.contains("请切换到 main 分支")) {
            return diag("BRANCH_NOT_MAIN", "当前不在配置的发布分支，无法发布",
                    "发布脚本要求工作区位于配置的发布分支 " + git.configuredBranch() + "。请先切换并同步远端，再重新发布。", evidence, false, null);
        }
        if (logText.contains("请安装并切换到 Node.js 22")) {
            return diag("NODE_VERSION", "本机 Node.js 版本不是 22",
                    "发布脚本要求 Node.js 22，且未在常见版本目录中找到。请安装 Node 22 或调整环境后重试。",
                    evidence, false, null);
        }
        if (logText.contains("本地落后于远端") || logText.contains("远端已有新提交")) {
            return diag("REMOTE_DIVERGED", "本地与远端发布分支不一致",
                    "远端发布分支已包含本地没有的提交，或构建期间远端被更新。请先同步远端发布分支，再重新发布。",
                    evidence, false, null);
        }
        if (logText.contains("缺少源码文件") || logText.contains("未找到可执行的 deploy.sh")) {
            return diag("ENV_MISSING", "发布脚本或源码文件缺失",
                    "工作区缺少 deploy.sh 或必需的源码文件，请检查工作区路径与仓库完整性。", evidence, false, null);
        }

        // 5) Build / test failures: must be fixed in code before retrying.
        if (looksLikeBuildOrTestFailure(logText, logLower)) {
            return diag("BUILD_OR_TEST_FAILED", "构建或测试未通过，需要修复代码后重试",
                    "发布脚本在测试 / 构建阶段失败，日志中出现了构建或测试错误。"
                            + "这类失败不会自动重试，请根据任务日志定位并修复后重新发布。",
                    evidence, false, null);
        }

        // 6) Push / network failures are often transient.
        if (logLower.contains("could not read from remote") || logLower.contains("permission denied")
                || logLower.contains("connection timed out") || logLower.contains("failed to push")
                || logLower.contains("无法连接") || logLower.contains("could not resolve host")
                || error.contains("退出码 128")) {
            if (remoteIsTarget || siteMatchesTarget || siteMatchesHead) {
                return diag("PUSH_NETWORK", "推送阶段网络异常，但远端版本已就绪",
                        "日志显示推送阶段出现网络或凭据异常，但远端发布分支 / 线上页面已经是目标版本，"
                                + "自动修复会做只读核验确认。", evidence, true, ACTION_VERIFY);
            }
            return diag("PUSH_NETWORK", "推送阶段网络异常，可重新发布",
                    "日志显示推送或拉取远端时发生网络异常，请检查网络后重新发布。", evidence, true, ACTION_PUBLISH);
        }

        // 7) Fallback based on evidence gathered from Git and the live site.
        if (target != null && siteHasContent && targetIncludedInLive) {
            return diag("UNKNOWN_RECOVERABLE", "线上已是本次版本，但任务记录为失败",
                    "未能从错误信息中匹配到已知模式，但线上版本与本次发布目标一致。"
                            + "自动修复会重新执行只读核验并补记结果。", evidence, true, ACTION_VERIFY);
        }
        if (targetIncludedInLive) {
            return diag("UNKNOWN_RECOVERABLE", "远端已是本地最新提交，但任务未确认成功",
                    "任务失败原因未能归入已知类别；远端发布分支与本地 HEAD 一致。"
                            + "可先执行只读线上核验，确认线上版本。", evidence, true, ACTION_VERIFY);
        }
        return diag("UNKNOWN", "未能自动判断失败原因",
                "请展开任务日志查看最后的错误输出；如需帮助，请保留任务编号与日志。"
                        + "当前证据不足以安全地自动修复，建议核对后手动重试。",
                evidence, false, null);
    }

    private PublishModels.PublishDiagnosis diag(String category, String title, String detail,
                                                List<String> evidence, boolean repairable, String action) {
        // Keep only a handful of evidence lines and cap each to stay readable / persistable.
        List<String> trimmed = new ArrayList<>();
        for (String line : evidence) {
            if (line == null || line.isBlank()) {
                continue;
            }
            if (trimmed.size() >= 8) {
                break;
            }
            trimmed.add(line.length() > 240 ? line.substring(0, 240) : line);
        }
        return new PublishModels.PublishDiagnosis(category, title,
                detail == null ? "" : detail.length() > 1000 ? detail.substring(0, 1000) : detail,
                trimmed, repairable, action);
    }

    // ------------------------------------------------------------------ log helpers

    private String readLogTail(PublishJob job) {
        Path path = workspace.logsDir().resolve("job-" + job.getId() + ".log");
        if (!Files.isRegularFile(path)) {
            return "";
        }
        try {
            long length = Files.size(path);
            try (var channel = Files.newByteChannel(path)) {
                long start = Math.max(0, length - LOG_TAIL_BYTES);
                channel.position(start);
                byte[] bytes = new byte[(int) Math.min(length, LOG_TAIL_BYTES)];
                var buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                    // keep reading
                }
                String text = new String(bytes, 0, buffer.position(), StandardCharsets.UTF_8);
                if (start > 0) {
                    // Drop a possibly broken first line after cutting mid-file.
                    int nl = text.indexOf('\n');
                    if (nl >= 0) {
                        text = text.substring(nl + 1);
                    }
                }
                return text;
            }
        } catch (IOException e) {
            log.debug("Could not read log for job {}: {}", job.getId(), e.getMessage());
            return "";
        }
    }

    private static int countGatewayErrors(String logLower) {
        int count = 0;
        count += countOccurrences(logLower, "returned error: 502");
        count += countOccurrences(logLower, "returned error: 504");
        count += countOccurrences(logLower, "returned error: 503");
        count += countOccurrences(logLower, "returned error: 522");
        count += countOccurrences(logLower, "returned error: 524");
        count += countOccurrences(logLower, "operation timed out");
        count += countOccurrences(logLower, "connection timed out");
        count += countOccurrences(logLower, "failed to connect");
        count += countOccurrences(logLower, "the requested url returned error: 000");
        count += countOccurrences(logLower, "upstream error");
        return count;
    }

    private static boolean looksLikeBuildOrTestFailure(String logText, String logLower) {
        if (logLower.contains("err_pnpm") || logLower.contains("npm err!") || logLower.contains("elifecycle")
                || logLower.contains("build failed") || logLower.contains("failed to build")
                || logLower.contains("not ok ") || logLower.contains("tests failed")
                || logText.contains("Tests failed") || logText.contains("测试失败")) {
            return true;
        }
        // `pnpm test` / `pnpm build` failures end with an obvious error block.
        return logLower.contains("error: command failed") || logLower.contains("command failed with exit code");
    }

    private static int countOccurrences(String text, String needle) {
        if (text == null || needle == null || needle.isEmpty()) {
            return 0;
        }
        int count = 0;
        int from = 0;
        while (true) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + needle.length();
        }
    }

    private static String lastMatch(Pattern pattern, String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        Matcher matcher = pattern.matcher(text);
        String last = null;
        while (matcher.find()) {
            last = matcher.group(1);
        }
        return last;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static boolean isValidCommit(String value) {
        return value != null && value.matches("[0-9a-f]{7,40}");
    }

    private String full(String shortSha) {
        String head = git.currentCommit();
        if (shortSha.length() >= 40) {
            return shortSha;
        }
        if (head != null && head.startsWith(shortSha)) {
            return head;
        }
        String remote = git.remoteBranchHead(git.branch());
        if (remote != null && remote.startsWith(shortSha)) {
            return remote;
        }
        return shortSha;
    }

    public static String shortSha(String sha) {
        return sha == null ? "—" : sha.length() > 10 ? sha.substring(0, 10) : sha;
    }

    // ------------------------------------------------------------------ live site probing

    /**
     * Best-effort live probe with several attempts to ride out the intermittent
     * CDN gateway errors (502/504/timeouts) observed in production.
     */
    public SiteProbe probeSite() {
        String base = properties.getSiteUrl();
        if (base == null || base.isBlank()) {
            return new SiteProbe(false, null, 0, 0, "未配置站点地址", false);
        }
        String url = base.replaceAll("/+$", "") + "/?__release=diagnose-" + System.nanoTime();
        String lastError = null;
        int failures = 0;
        for (int attempt = 1; attempt <= SITE_ATTEMPTS; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(SITE_TIMEOUT_SECONDS))
                        .header("Cache-Control", "no-cache")
                        .header("User-Agent", "blog-platform-diagnosis/1.0")
                        .GET().build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() == 200) {
                    Matcher matcher = REVISION.matcher(response.body());
                    if (matcher.find()) {
                        boolean healthOk = probeHealth(base);
                        return new SiteProbe(true, matcher.group(1), attempt, failures, null, healthOk);
                    }
                    lastError = "HTTP 200 但页面缺少 blog-revision";
                } else {
                    lastError = "HTTP " + response.statusCode() + " " + bodySnippet(response.body());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastError = "探测被中断";
                break;
            } catch (Exception e) {
                String message = e.getMessage();
                lastError = e.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
            }
            failures++;
            if (attempt < SITE_ATTEMPTS) {
                try {
                    Thread.sleep(SITE_RETRY_PAUSE_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return new SiteProbe(false, null, SITE_ATTEMPTS, failures, lastError == null ? "未知错误" : lastError, false);
    }

    private boolean probeHealth(String base) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base.replaceAll("/+$", "") + "/api/health?__release=diagnose-" + System.nanoTime()))
                    .timeout(Duration.ofSeconds(SITE_TIMEOUT_SECONDS))
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", "blog-platform-diagnosis/1.0")
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() == 200 && response.body().contains("\"status\"")
                    && response.body().contains("healthy");
        } catch (Exception e) {
            return false;
        }
    }

    private static String bodySnippet(String body) {
        if (body == null) {
            return "";
        }
        String compact = body.replaceAll("\\s+", " ").strip();
        return compact.length() > 100 ? compact.substring(0, 100) : compact;
    }
}
