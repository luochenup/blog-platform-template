package com.example.blogplatform.publish;

import com.example.blogplatform.config.GitService;
import com.example.blogplatform.domain.PublishJob;

import java.time.Instant;
import java.util.List;

public final class PublishModels {

    private PublishModels() {
    }

    /** Structured failure diagnosis shown in the publish center. */
    public record PublishDiagnosis(
            String category,
            String title,
            String detail,
            List<String> evidence,
            boolean repairable,
            String repairAction
    ) {
    }

    public record PublishJobView(
            Long id,
            String type,
            String status,
            String commitBefore,
            String commitAfter,
            String operator,
            Integer exitCode,
            String errorMessage,
            String summary,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            PublishDiagnosis diagnosis,
            Long repairOf,
            Boolean autoRepair,
            Integer autoRepairAttempt
    ) {
        public static PublishJobView from(PublishJob job) {
            List<String> evidence = job.getDiagnosisEvidence() == null || job.getDiagnosisEvidence().isBlank()
                    ? List.of()
                    : List.of(job.getDiagnosisEvidence().split("\\n"));
            PublishDiagnosis diagnosis = null;
            if (job.getDiagnosisTitle() != null || job.getFailureCategory() != null) {
                diagnosis = new PublishDiagnosis(
                        job.getFailureCategory(),
                        job.getDiagnosisTitle(),
                        job.getDiagnosisDetail(),
                        evidence,
                        Boolean.TRUE.equals(job.getRepairable()),
                        job.getRepairAction());
            }
            return new PublishJobView(job.getId(), job.getType(), job.getStatus(), job.getCommitBefore(),
                    job.getCommitAfter(), job.getOperator(), job.getExitCode(), job.getErrorMessage(),
                    job.getSummary(), job.getCreatedAt(), job.getStartedAt(), job.getFinishedAt(),
                    job.getDurationMs(), diagnosis, job.getRepairOf(), job.getAutoRepair(),
                    job.getAutoRepairAttempt());
        }
    }

    public record PendingChanges(
            int total,
            int articles,
            int images,
            int other,
            List<GitService.GitChange> changes,
            int moments
    ) {
    }

    public record PublishState(
            boolean running,
            PublishJobView activeJob,
            PublishJobView lastSuccess,
            PublishJobView lastFailure,
            PendingChanges pending,
            boolean deployEnabled,
            String branch,
            String commitShort,
            String siteUrl
    ) {
    }

    public record PublishRequest(String type, Boolean includeOtherChanges) {
    }

    public record StartResponse(PublishJobView job) {
    }

    public record JobListResponse(List<PublishJobView> items, long total, int page, int size) {
    }

    public record LogChunk(Long jobId, String content, long nextOffset, boolean done, String status) {
    }

    public record CancelResponse(PublishJobView job) {
    }

    public record RepairResponse(PublishJobView job, PublishDiagnosis diagnosis) {
    }
}
