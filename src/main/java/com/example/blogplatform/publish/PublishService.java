package com.example.blogplatform.publish;

import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import com.example.blogplatform.domain.PublishJob;
import com.example.blogplatform.domain.PublishJobRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the existing deploy.sh pipeline as a managed background job with live
 * logs, single-flight enforcement and cancellation. The platform never pushes
 * to Git itself: deploy.sh remains the single source of truth for releases.
 */
@Service
public class PublishService {

    private static final Logger log = LoggerFactory.getLogger(PublishService.class);
    private static final Set<String> ACTIVE = Set.of("QUEUED", "RUNNING");
    private static final Set<String> JOB_TYPES = Set.of("PUBLISH", "FAST_PUBLISH", "DRY_RUN", "VERIFY");
    /** Job types that actually release content to production and count as "last success". */
    private static final List<String> RELEASE_TYPES = List.of("PUBLISH", "FAST_PUBLISH");
    private static final int LOG_CHUNK_LIMIT = 512 * 1024;

    private final PublishJobRepository repository;
    private final WorkspaceService workspace;
    private final GitService git;
    private final PlatformProperties properties;
    private final AuditService audit;
    private final PublishDiagnosisService diagnosisService;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "blog-publish-worker");
        t.setDaemon(true);
        return t;
    });
    /** Diagnosis + automatic repair runs separately so failure handling never blocks the publish worker. */
    private final ExecutorService repairExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "blog-publish-repair");
        t.setDaemon(true);
        return t;
    });
    private final Map<Long, Process> processes = new ConcurrentHashMap<>();
    private final Map<Long, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
    private final Object lock = new Object();

    public PublishService(PublishJobRepository repository, WorkspaceService workspace, GitService git,
                          PlatformProperties properties, AuditService audit,
                          PublishDiagnosisService diagnosisService) {
        this.repository = repository;
        this.workspace = workspace;
        this.git = git;
        this.properties = properties;
        this.audit = audit;
        this.diagnosisService = diagnosisService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterruptedJobs() {
        List<PublishJob> active = repository.findByStatusIn(new ArrayList<>(ACTIVE));
        Set<Long> toDiagnose = new LinkedHashSet<>();
        for (PublishJob job : active) {
            job.setStatus("FAILED");
            job.setErrorMessage("平台服务在任务执行期间重启，任务已中断；正在自动诊断并修复。");
            job.setSummary("服务重启，任务中断");
            job.setFinishedAt(Instant.now());
            job.setDurationMs(job.getStartedAt() == null ? null
                    : Duration.between(job.getStartedAt(), job.getFinishedAt()).toMillis());
            repository.save(job);
            audit.record(job.getOperator(), "PUBLISH_FINISH", "job#" + job.getId(),
                    "服务重启导致任务 #" + job.getId() + " 中断，等待自动诊断与修复");
            log.warn("Marked interrupted publish job {} as FAILED", job.getId());
            toDiagnose.add(job.getId());
        }
        // Backfill failures created before the diagnostic engine existed (or left without a diagnosis),
        // so an upgrade / restart can both explain and automatically repair the last failed release.
        Long newestFailed = null;
        PublishJob newest = repository.findFirstByStatusOrderByFinishedAtDesc("FAILED").orElse(null);
        if (newest != null) {
            newestFailed = newest.getId();
        }
        for (PublishJob job : repository.findTop20ByStatusOrderByFinishedAtDesc("FAILED")) {
            if (job.getDiagnosisTitle() == null) {
                toDiagnose.add(job.getId());
            }
        }
        for (Long jobId : toDiagnose) {
            final boolean mayAutoRepair = jobId.equals(newestFailed);
            repairExecutor.submit(() -> diagnoseAndMaybeRepair(jobId, mayAutoRepair));
        }
    }

    @PreDestroy
    void shutdown() {
        processes.values().forEach(p -> {
            try {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            } catch (Exception ignored) {
            }
        });
        executor.shutdownNow();
        repairExecutor.shutdownNow();
    }

    // ------------------------------------------------------------------ state and history

    public PublishModels.PublishState state() {
        PublishJob active = repository.findByStatusIn(new ArrayList<>(ACTIVE)).stream().findFirst().orElse(null);
        PublishJob lastSuccess = repository.findFirstByTypeInAndStatusOrderByFinishedAtDesc(RELEASE_TYPES, "SUCCESS").orElse(null);
        PublishJob lastFailure = repository.findFirstByStatusOrderByFinishedAtDesc("FAILED").orElse(null);
        GitService.Snapshot snapshot = git.snapshot();
        return new PublishModels.PublishState(
                active != null,
                active == null ? null : PublishModels.PublishJobView.from(active),
                lastSuccess == null ? null : PublishModels.PublishJobView.from(lastSuccess),
                lastFailure == null ? null : PublishModels.PublishJobView.from(lastFailure),
                pendingChanges(snapshot.changes(), git.unpushedCommits(20)),
                properties.getDeploy().isEnabled(),
                snapshot.branch(),
                snapshot.shortCommit(),
                properties.getSiteUrl()
        );
    }

    public PublishModels.PendingChanges pendingChanges() {
        return pendingChanges(git.status(), git.unpushedCommits(20));
    }

    /** Builds pending changes from already-read working-tree status and unpushed commits. */
    public PublishModels.PendingChanges pendingChanges(List<GitService.GitChange> statusChanges,
                                                       List<String> unpushedCommits) {
        List<GitService.GitChange> changes = new ArrayList<>(statusChanges);
        // Local commits ahead of the configured remote branch are pushed by the
        // deployment command too. Surface
        // them as "other" changes so they are visible and must be confirmed.
        for (String commit : unpushedCommits) {
            changes.add(new GitService.GitChange("本地提交 · " + commit, "", "", "LOCAL", "other"));
        }
        int articles = 0;
        int images = 0;
        int moments = 0;
        int other = 0;
        for (GitService.GitChange change : changes) {
            switch (change.kind()) {
                case "article" -> articles++;
                case "image" -> images++;
                case "moment" -> moments++;
                default -> other++;
            }
        }
        return new PublishModels.PendingChanges(changes.size(), articles, images, other, changes, moments);
    }

    public PublishModels.JobListResponse listJobs(int page, int size) {
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(1, page);
        Page<PublishJob> result = repository.findAllByOrderByCreatedAtDescIdDesc(PageRequest.of(safePage - 1, safeSize));
        return new PublishModels.JobListResponse(
                result.getContent().stream().map(PublishModels.PublishJobView::from).toList(),
                result.getTotalElements(), safePage, safeSize);
    }

    public PublishModels.PublishJobView getJob(long id) {
        return PublishModels.PublishJobView.from(findJob(id));
    }

    private PublishJob findJob(long id) {
        return repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("JOB_NOT_FOUND", "发布任务不存在：" + id));
    }

    public List<PublishModels.PublishJobView> recent(int limit) {
        return repository.findAllByOrderByCreatedAtDescIdDesc(PageRequest.of(0, limit))
                .getContent().stream().map(PublishModels.PublishJobView::from).toList();
    }

    public PublishModels.PublishJobView lastSuccess() {
        return repository.findFirstByTypeInAndStatusOrderByFinishedAtDesc(RELEASE_TYPES, "SUCCESS")
                .map(PublishModels.PublishJobView::from).orElse(null);
    }

    // ------------------------------------------------------------------ start / cancel

    public PublishModels.StartResponse start(String type, String operator, boolean includeOtherChanges) {
        String normalized = type == null ? "" : type.strip().toUpperCase();
        if (!JOB_TYPES.contains(normalized)) {
            throw ApiException.badRequest("INVALID_JOB_TYPE", "任务类型只能是 PUBLISH、FAST_PUBLISH、DRY_RUN 或 VERIFY");
        }
        if (!properties.getDeploy().isEnabled()) {
            throw ApiException.conflict("DEPLOY_DISABLED", "请在「连接与配置」中开启线上发布");
        }
        boolean release = RELEASE_TYPES.contains(normalized);
        if (release) {
            PublishModels.PendingChanges pending = pendingChanges();
            if (pending.total() == 0) {
                // deploy.sh would skip anyway; make that explicit instead of pretending to deploy.
                throw ApiException.conflict("NOTHING_TO_PUBLISH",
                        "当前没有待发布的改动。可先编辑文章或图床，再回来发布。");
            }
            if (normalized.equals("FAST_PUBLISH") && pending.other() > 0) {
                // Fast mode skips the local production build, so only allow it when the
                // release is purely content. Code/config changes must go through the full
                // build preflight to keep fast publishes accurate.
                throw ApiException.conflict("FAST_PUBLISH_REQUIRES_FULL",
                        "快速发布仅支持文章、说说和图片等内容改动；当前还有 " + pending.other()
                                + " 个代码/配置改动，请使用「正式发布上线」（会先在本地完整构建校验）。",
                        Map.of("other", pending.other(),
                                "changes", pending.changes().stream().filter(c -> "other".equals(c.kind())).toList()));
            }
            if (normalized.equals("PUBLISH") && pending.other() > 0 && !includeOtherChanges) {
                throw ApiException.conflict("UNRELATED_CHANGES",
                        "工作区还有 " + pending.other() + " 个内容以外的改动，正式发布时会一并推送。请确认后再发布。",
                        Map.of("other", pending.other(),
                                "changes", pending.changes().stream().filter(c -> "other".equals(c.kind())).toList()));
            }
        }
        PublishJob job = queueNewJob(normalized, operator, null, false, null, false);
        audit.record(operator, "PUBLISH_START", normalized, "创建" + typeLabel(normalized) + "任务 #" + job.getId());
        dispatch(job);
        return new PublishModels.StartResponse(PublishModels.PublishJobView.from(findJob(job.getId())));
    }

    /**
     * Re-runs the diagnostic engine for a finished job and returns the updated job. This is
     * also the server-side "find the cause" step used by the UI after a failed submission.
     */
    public PublishModels.PublishJobView diagnose(long id) {
        PublishJob job = findJob(id);
        if (ACTIVE.contains(job.getStatus())) {
            return PublishModels.PublishJobView.from(job);
        }
        if (managed()) return PublishModels.PublishJobView.from(job);
        PublishModels.PublishDiagnosis diagnosis = diagnosisService.diagnose(job);
        persistDiagnosis(job, diagnosis);
        return PublishModels.PublishJobView.from(job);
    }

    /**
     * Starts the repair step recommended by the diagnosis. The repair never mutates code or
     * content on its own: it either runs a read-only VERIFY, or retries a PUBLISH that the
     * operator explicitly requested.
     */
    public PublishModels.RepairResponse repair(long id, String operator, boolean includeOtherChanges) {
        if (managed()) throw ApiException.badRequest("MANAGED_RETRY", "请根据任务日志修复配置后，在发布中心重新发起任务");
        PublishJob job = findJob(id);
        if (ACTIVE.contains(job.getStatus())) {
            throw ApiException.conflict("JOB_RUNNING", "该任务仍在运行，请等待结束后再诊断修复",
                    Map.of("activeJob", PublishModels.PublishJobView.from(job)));
        }
        if ("CANCELLED".equals(job.getStatus())) {
            throw ApiException.conflict("JOB_CANCELLED", "已取消的任务不会自动修复，请重新发起发布");
        }
        long rootId = job.getRepairOf() != null ? job.getRepairOf() : job.getId();
        PublishJob root = findJob(rootId);
        for (PublishJob child : repository.findByRepairOfOrderByIdAsc(rootId)) {
            if ("SUCCESS".equals(child.getStatus())) {
                throw ApiException.conflict("ALREADY_REPAIRED", "该任务已经由修复任务 #" + child.getId() + " 修复成功",
                        Map.of("repairJob", PublishModels.PublishJobView.from(child)));
            }
        }
        if ("SUCCESS".equals(root.getStatus()) || "SUCCESS".equals(job.getStatus())) {
            throw ApiException.conflict("JOB_ALREADY_SUCCEEDED", "任务已经成功，无需修复");
        }

        PublishModels.PublishDiagnosis diagnosis = diagnosisService.diagnose(job);
        persistDiagnosis(job, diagnosis);
        if (!diagnosis.repairable() || diagnosis.repairAction() == null) {
            throw ApiException.conflict("JOB_NOT_REPAIRABLE",
                    diagnosis.title() == null ? "自动诊断未找到可执行的修复动作" : diagnosis.title(), diagnosis);
        }
        String action = diagnosis.repairAction();
        PublishModels.PendingChanges pending = pendingChanges();
        if ("PUBLISH".equals(action) && pending.total() == 0) {
            action = "VERIFY";
        }
        if ("PUBLISH".equals(action) && pending.other() > 0 && !includeOtherChanges) {
            throw ApiException.conflict("UNRELATED_CHANGES",
                    "工作区还有 " + pending.other() + " 个内容以外的改动，重新发布时会一并推送。请确认后再修复。",
                    Map.of("other", pending.other(),
                            "changes", pending.changes().stream().filter(c -> "other".equals(c.kind())).toList()));
        }
        int attempt = (int) repository.countByRepairOf(rootId) + 1;
        PublishJob repair;
        synchronized (lock) {
            ensureNoActiveJob();
            repair = queueNewJob(action, operator, rootId, false, attempt, true);
        }
        audit.record(operator, "PUBLISH_REPAIR", "job#" + job.getId(),
                "诊断：" + diagnosis.title() + "；创建修复任务 #" + repair.getId() + "（" + typeLabel(action) + "）");
        dispatch(repair);
        return new PublishModels.RepairResponse(PublishModels.PublishJobView.from(findJob(repair.getId())), diagnosis);
    }

    public PublishModels.CancelResponse cancel(long id, String operator) {
        PublishJob job = findJob(id);
        if (!ACTIVE.contains(job.getStatus())) {
            throw ApiException.conflict("JOB_NOT_RUNNING", "任务已经结束，无法取消");
        }
        AtomicBoolean flag = cancelFlags.get(id);
        if (flag != null) {
            flag.set(true);
        }
        Process process = processes.get(id);
        if (process != null) {
            try {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroy();
            } catch (Exception e) {
                log.warn("Cancel signal issue for job {}: {}", id, e.getMessage());
            }
        }
        audit.record(operator, "PUBLISH_CANCEL", "job#" + id, "请求取消任务 #" + id);
        return new PublishModels.CancelResponse(PublishModels.PublishJobView.from(findJob(id)));
    }

    // ------------------------------------------------------------------ execution

    private PublishJob queueNewJob(String type, String operator, Long repairOf, boolean autoRepair,
                                   Integer attempt, boolean skipActiveCheck) {
        synchronized (lock) {
            if (!skipActiveCheck) {
                ensureNoActiveJob();
            }
            PublishJob job = new PublishJob();
            job.setType(type);
            job.setStatus("QUEUED");
            job.setOperator(operator);
            job.setCommitBefore(git.currentCommit());
            job.setCreatedAt(Instant.now());
            job.setSummary(queuedSummary(type));
            job.setRepairOf(repairOf);
            job.setAutoRepair(autoRepair);
            job.setAutoRepairAttempt(attempt);
            job = repository.save(job);
            job.setLogFile("job-" + job.getId() + ".log");
            repository.save(job);
            cancelFlags.put(job.getId(), new AtomicBoolean(false));
            return job;
        }
    }

    private void ensureNoActiveJob() {
        List<PublishJob> active = repository.findByStatusIn(new ArrayList<>(ACTIVE));
        if (!active.isEmpty()) {
            throw ApiException.conflict("JOB_RUNNING", "已有发布任务正在执行，请等待完成",
                    Map.of("activeJob", PublishModels.PublishJobView.from(active.get(0))));
        }
    }

    private void dispatch(PublishJob job) {
        final long jobId = job.getId();
        try {
            executor.submit(() -> execute(jobId));
        } catch (Exception e) {
            markFailed(job, -1, "无法调度发布任务：" + e.getMessage());
        }
    }

    private void persistDiagnosis(PublishJob job, PublishModels.PublishDiagnosis diagnosis) {
        if (diagnosis == null) {
            return;
        }
        job.setFailureCategory(diagnosis.category());
        job.setDiagnosisTitle(diagnosis.title());
        job.setDiagnosisDetail(diagnosis.detail());
        job.setDiagnosisEvidence(String.join("\n", diagnosis.evidence()));
        job.setRepairable(diagnosis.repairable());
        job.setRepairAction(diagnosis.repairAction());
        repository.save(job);
    }

    /**
     * Runs after any job reaches a terminal state: diagnose failures, persist the result, and
     * (when enabled and safe) start the recommended repair automatically.
     */
    private void diagnoseAndMaybeRepair(long jobId, boolean allowAutoRepair) {
        PublishJob job = repository.findById(jobId).orElse(null);
        if (managed()) return;
        if (job == null || ACTIVE.contains(job.getStatus())) {
            return;
        }
        if ("SUCCESS".equals(job.getStatus())) {
            return;
        }
        PublishModels.PublishDiagnosis diagnosis;
        try {
            diagnosis = diagnosisService.diagnose(job);
            persistDiagnosis(job, diagnosis);
        } catch (Exception e) {
            log.warn("Diagnosis failed for job {}: {}", jobId, e.getMessage());
            return;
        }
        if (!"FAILED".equals(job.getStatus())) {
            return;
        }
        if (!allowAutoRepair || !properties.getDeploy().isAutoRepair()
                || !diagnosis.repairable() || diagnosis.repairAction() == null) {
            return;
        }
        if (!RELEASE_TYPES.contains(job.getType()) && !"VERIFY".equals(job.getType())) {
            return;
        }
        long rootId = job.getRepairOf() != null ? job.getRepairOf() : job.getId();
        if (repository.existsByRepairOfAndStatus(rootId, "SUCCESS")) {
            return;
        }
        int maxAttempts = Math.max(0, properties.getDeploy().getAutoRepairMaxAttempts());
        int attempts = (int) repository.countByRepairOfAndAutoRepairTrue(rootId);
        if (attempts >= maxAttempts) {
            return;
        }
        String action = diagnosis.repairAction();
        PublishJob repair;
        synchronized (lock) {
            if (!repository.findByStatusIn(new ArrayList<>(ACTIVE)).isEmpty()) {
                log.info("Skipping automatic repair for job {}: another job is active", jobId);
                return;
            }
            if ("PUBLISH".equals(action)) {
                PublishModels.PendingChanges pending = pendingChanges();
                if (pending.total() == 0) {
                    action = "VERIFY";
                } else if (pending.other() > 0) {
                    // Never push unrelated code/config changes without explicit operator confirmation.
                    log.info("Automatic PUBLISH repair skipped for job {}: unrelated changes require confirmation", jobId);
                    return;
                }
            }
            repair = queueNewJob(action, "auto-repair", rootId, true, attempts + 1, true);
        }
        audit.record("auto-repair", "PUBLISH_REPAIR", "job#" + jobId,
                "自动诊断：" + diagnosis.title() + "；自动创建修复任务 #" + repair.getId() + "（" + typeLabel(action) + "）");
        log.info("Auto-repair job {} created for failed job {} ({})", repair.getId(), jobId, action);
        dispatch(repair);
    }

    private void execute(long jobId) {
        PublishJob job = repository.findById(jobId).orElse(null);
        if (job == null) {
            return;
        }
        AtomicBoolean cancelled = cancelFlags.computeIfAbsent(jobId, k -> new AtomicBoolean(false));
        Path logPath = workspace.logsDir().resolve("job-" + jobId + ".log");
        job.setStatus("RUNNING");
        job.setStartedAt(Instant.now());
        job.setSummary(runningSummary(job.getType()));
        repository.save(job);
        try {
            Files.createDirectories(logPath.getParent());
            String command = managed() ? ManagedPublishCommand.prepare(job.getType(), workspace) : commandFor(job.getType());
            if (cancelled.get()) {
                job.setStatus("CANCELLED"); job.setSummary("已取消"); job.setFinishedAt(Instant.now()); repository.save(job); return;
            }
            appendPreamble(logPath, job, command);
            ProcessBuilder builder = new ProcessBuilder(shell(), "-c", command);
            builder.directory(workspace.root().toFile());
            builder.redirectErrorStream(true);
            Map<String, String> env = builder.environment();
            env.put("TERM", "dumb");
            env.put("FORCE_COLOR", "0");
            com.example.blogplatform.config.GitCredentials.configure(builder, workspace);
            Process process = builder.start();
            processes.put(jobId, process);
            Thread pump = new Thread(() -> pumpOutput(process.getInputStream(), logPath), "publish-log-" + jobId);
            pump.setDaemon(true);
            pump.start();

            long timeoutSeconds = Math.max(1, properties.getDeploy().getTimeoutMinutes()) * 60L;
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                killTree(process);
                pump.join(2000);
                appendLine(logPath, "\n[blog-platform] 任务超过 " + properties.getDeploy().getTimeoutMinutes() + " 分钟，已终止。\n");
                markFailed(job, -1, "发布超时（超过 " + properties.getDeploy().getTimeoutMinutes() + " 分钟）");
            } else {
                pump.join(3000);
                int exit = process.exitValue();
                if (cancelled.get()) {
                    job.setStatus("CANCELLED");
                    job.setExitCode(exit);
                    job.setErrorMessage("任务已由管理员取消");
                    job.setSummary("已取消");
                    job.setFinishedAt(Instant.now());
                    job.setDurationMs(Duration.between(job.getStartedAt(), job.getFinishedAt()).toMillis());
                    repository.save(job);
                    appendLine(logPath, "\n[blog-platform] 任务已取消。\n");
                    audit.record(job.getOperator(), "PUBLISH_FINISH", "job#" + jobId, "任务 #" + jobId + " 已取消");
                } else if (exit == 0) {
                    job.setStatus("SUCCESS");
                    job.setExitCode(0);
                    job.setSummary(successSummary(job.getType()));
                    job.setErrorMessage(null);
                    job.setCommitAfter(git.currentCommit());
                    job.setFinishedAt(Instant.now());
                    job.setDurationMs(Duration.between(job.getStartedAt(), job.getFinishedAt()).toMillis());
                    repository.save(job);
                    appendLine(logPath, "\n[blog-platform] 任务完成，耗时 " + formatDuration(job.getDurationMs()) + "。\n");
                    audit.record(job.getOperator(), "PUBLISH_FINISH", "job#" + jobId,
                            typeLabel(job.getType()) + "成功，耗时 " + formatDuration(job.getDurationMs()));
                    promoteRepairedRoot(job, logPath);
                } else {
                    markFailed(job, exit, "命令以退出码 " + exit + " 结束，请查看任务日志");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markFailed(job, -1, "任务被中断");
        } catch (Exception e) {
            log.error("Publish job {} failed", jobId, e);
            markFailed(job, -1, "任务执行异常：" + e.getMessage());
        } finally {
            processes.remove(jobId);
            if (!cancelled.get()) {
                PublishJob current = repository.findById(jobId).orElse(null);
                if (current != null && "FAILED".equals(current.getStatus())) {
                    final long failedId = jobId;
                    try {
                        repairExecutor.submit(() -> diagnoseAndMaybeRepair(failedId, true));
                    } catch (Exception e) {
                        log.debug("Could not schedule diagnosis for job {}: {}", failedId, e.getMessage());
                    }
                }
            }
        }
    }

    /** A successful repair resolves its original failed job so history and "last success" stay coherent. */
    private void promoteRepairedRoot(PublishJob repair, Path logPath) {
        Long rootId = repair.getRepairOf();
        if (rootId == null) {
            return;
        }
        PublishJob root = repository.findById(rootId).orElse(null);
        if (root == null || "SUCCESS".equals(root.getStatus())) {
            return;
        }
        root.setStatus("SUCCESS");
        root.setExitCode(0);
        root.setErrorMessage(null);
        root.setSummary("已自动修复并确认上线");
        root.setCommitAfter(repair.getCommitAfter());
        root.setFinishedAt(Instant.now());
        if (root.getStartedAt() != null) {
            root.setDurationMs(Duration.between(root.getStartedAt(), root.getFinishedAt()).toMillis());
        }
        repository.save(root);
        appendLine(workspace.logsDir().resolve("job-" + rootId + ".log"),
                "\n[blog-platform] 已由修复任务 #" + repair.getId() + "（" + typeLabel(repair.getType())
                        + "）确认修复，任务状态更新为成功。\n");
        audit.record(repair.getOperator(), "PUBLISH_REPAIR_SUCCESS", "job#" + rootId,
                "修复任务 #" + repair.getId() + " 成功，原任务 #" + rootId + " 已恢复为成功");
    }

    private void pumpOutput(InputStream input, Path logPath) {
        try (InputStream in = input;
             BufferedWriter writer = Files.newBufferedWriter(logPath, StandardCharsets.UTF_8,
                     java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                writer.write(new String(buffer, 0, read, StandardCharsets.UTF_8));
                writer.flush();
            }
        } catch (IOException e) {
            log.debug("Log pump stopped: {}", e.getMessage());
        }
    }

    private void appendPreamble(Path logPath, PublishJob job, String command) throws IOException {
        String preamble = "============================================================\n"
                + "博客发布台 · " + typeLabel(job.getType()) + " 任务 #" + job.getId() + "\n"
                + "时间：" + java.time.LocalDateTime.now(com.example.blogplatform.common.TimeUtils.ZONE)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "\n"
                + "工作区：" + workspace.root() + "\n"
                + "命令：" + command + "\n"
                + "分支：" + git.branch() + " @ " + git.shortCommit() + "\n"
                + "============================================================\n\n";
        Files.writeString(logPath, preamble, StandardCharsets.UTF_8);
    }

    private static void appendLine(Path logPath, String text) {
        try {
            Files.writeString(logPath, text, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }

    private void markFailed(PublishJob job, int exitCode, String message) {
        job.setStatus("FAILED");
        job.setExitCode(exitCode);
        job.setErrorMessage(message);
        job.setSummary("执行失败");
        job.setFinishedAt(Instant.now());
        if (job.getStartedAt() != null) {
            job.setDurationMs(Duration.between(job.getStartedAt(), job.getFinishedAt()).toMillis());
        }
        repository.save(job);
        appendLine(workspace.logsDir().resolve("job-" + job.getId() + ".log"), "\n[blog-platform] " + message + "\n");
        audit.record(job.getOperator(), "PUBLISH_FINISH", "job#" + job.getId(), typeLabel(job.getType()) + "失败：" + message);
    }

    private void killTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ log chunking

    public PublishModels.LogChunk logChunk(long id, long offset) {
        PublishJob job = findJob(id);
        Path logPath = workspace.logsDir().resolve("job-" + id + ".log");
        boolean done = !ACTIVE.contains(job.getStatus());
        try {
            if (!Files.exists(logPath)) {
                return new PublishModels.LogChunk(id, "", 0, done, job.getStatus());
            }
            long length = Files.size(logPath);
            long safeOffset = Math.max(0, Math.min(offset, length));
            if (safeOffset >= length) {
                return new PublishModels.LogChunk(id, "", length, done, job.getStatus());
            }
            int toRead = (int) Math.min(length - safeOffset, LOG_CHUNK_LIMIT);
            byte[] bytes = new byte[toRead];
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(logPath.toFile(), "r")) {
                raf.seek(safeOffset);
                raf.readFully(bytes);
            }
            // Avoid splitting a multi-byte UTF-8 character when truncating a large chunk.
            int charCount = toRead;
            if (safeOffset + toRead < length) {
                int cut = toRead - 1;
                while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
                    cut--;
                }
                // bytes[cut] is a leading byte; only cut here if it starts a multi-byte sequence.
                if (cut > 0 && (bytes[cut] & 0x80) != 0) {
                    charCount = cut;
                }
            }
            String content = new String(bytes, 0, charCount, StandardCharsets.UTF_8);
            long next = safeOffset + charCount;
            return new PublishModels.LogChunk(id, content, next, done, job.getStatus());
        } catch (IOException e) {
            throw ApiException.internal("读取任务日志失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ descriptors

    private String commandFor(String type) {
        PlatformProperties.Deploy deploy = properties.getDeploy();
        return switch (type) {
            case "PUBLISH" -> deploy.getPublishCommand();
            case "FAST_PUBLISH" -> deploy.getFastPublishCommand();
            case "DRY_RUN" -> deploy.getDryRunCommand();
            case "VERIFY" -> deploy.getVerifyCommand();
            default -> throw new IllegalArgumentException("Unknown job type " + type);
        };
    }

    private static String shell() {
        return Files.isExecutable(Path.of("/bin/bash")) ? "/bin/bash" : "/bin/sh";
    }

    public static String typeLabel(String type) {
        return switch (type) {
            case "PUBLISH" -> "正式发布";
            case "FAST_PUBLISH" -> "快速发布";
            case "DRY_RUN" -> "隔离预演";
            case "VERIFY" -> "线上核验";
            default -> type;
        };
    }

    private static String queuedSummary(String type) {
        return typeLabel(type) + "排队中";
    }

    private String runningSummary(String type) {
        if (managed()) return "VERIFY".equals(type) ? "正在检查站点可访问性…" : "正在捕获快照并执行配置的检查、构建与推送…";
        return switch (type) {
            case "PUBLISH" -> "正在测试、构建、推送并等待线上核验…";
            case "FAST_PUBLISH" -> "正在测试、推送并等待部署平台完成线上核验…";
            case "DRY_RUN" -> "正在隔离目录中测试并构建，不会推送…";
            case "VERIFY" -> "正在核验线上版本与健康接口…";
            default -> "执行中…";
        };
    }

    private boolean managed() { return "git".equals(properties.getDeploy().getMode()); }

    private String successSummary(String type) {
        if (managed()) return switch(type) {
            case "PUBLISH", "FAST_PUBLISH" -> "快照已推送，等待托管平台部署";
            case "DRY_RUN" -> "隔离构建检查通过，未推送";
            default -> "站点可访问（未验证版本）";
        };
        return switch (type) {
            case "PUBLISH" -> "已发布并确认新版上线";
            case "FAST_PUBLISH" -> "已快速发布并确认新版上线";
            case "DRY_RUN" -> "隔离预演通过，未推送";
            case "VERIFY" -> "线上版本核验通过";
            default -> "已完成";
        };
    }

    private static String formatDuration(Long millis) {
        if (millis == null) {
            return "-";
        }
        long seconds = millis / 1000;
        if (seconds < 60) {
            return seconds + " 秒";
        }
        return (seconds / 60) + " 分 " + (seconds % 60) + " 秒";
    }
}
