package com.example.blogplatform.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "publish_jobs", indexes = @Index(name = "idx_job_created", columnList = "createdAt"))
public class PublishJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 20)
    private String type;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(length = 60)
    private String commitBefore;

    @Column(length = 60)
    private String commitAfter;

    @Column(nullable = false, length = 80)
    private String operator;

    private Integer exitCode;

    @Column(length = 1000)
    private String errorMessage;

    @Column(length = 500)
    private String summary;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant startedAt;
    private Instant finishedAt;
    private Long durationMs;

    @Column(length = 300)
    private String logFile;

    /** Failure taxonomy produced by the diagnostic engine (e.g. VERIFY_TIMEOUT). */
    @Column(length = 60)
    private String failureCategory;

    /** Original failed job this job is repairing (null for normal publish jobs). */
    private Long repairOf;

    /** True when the platform scheduled this repair automatically. */
    private Boolean autoRepair;

    /** 1-based auto-repair attempt number within the repair chain. */
    private Integer autoRepairAttempt;

    @Column(length = 200)
    private String diagnosisTitle;

    @Column(length = 1200)
    private String diagnosisDetail;

    @Column(length = 1500)
    private String diagnosisEvidence;

    /** VERIFY | PUBLISH | NONE */
    @Column(length = 20)
    private String repairAction;

    private Boolean repairable;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getCommitBefore() {
        return commitBefore;
    }

    public void setCommitBefore(String commitBefore) {
        this.commitBefore = commitBefore;
    }

    public String getCommitAfter() {
        return commitAfter;
    }

    public void setCommitAfter(String commitAfter) {
        this.commitAfter = commitAfter;
    }

    public String getOperator() {
        return operator;
    }

    public void setOperator(String operator) {
        this.operator = operator;
    }

    public Integer getExitCode() {
        return exitCode;
    }

    public void setExitCode(Integer exitCode) {
        this.exitCode = exitCode;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public Long getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(Long durationMs) {
        this.durationMs = durationMs;
    }

    public String getLogFile() {
        return logFile;
    }

    public void setLogFile(String logFile) {
        this.logFile = logFile;
    }

    public String getFailureCategory() {
        return failureCategory;
    }

    public void setFailureCategory(String failureCategory) {
        this.failureCategory = failureCategory;
    }

    public Long getRepairOf() {
        return repairOf;
    }

    public void setRepairOf(Long repairOf) {
        this.repairOf = repairOf;
    }

    public Boolean getAutoRepair() {
        return autoRepair;
    }

    public void setAutoRepair(Boolean autoRepair) {
        this.autoRepair = autoRepair;
    }

    public Integer getAutoRepairAttempt() {
        return autoRepairAttempt;
    }

    public void setAutoRepairAttempt(Integer autoRepairAttempt) {
        this.autoRepairAttempt = autoRepairAttempt;
    }

    public String getDiagnosisTitle() {
        return diagnosisTitle;
    }

    public void setDiagnosisTitle(String diagnosisTitle) {
        this.diagnosisTitle = diagnosisTitle;
    }

    public String getDiagnosisDetail() {
        return diagnosisDetail;
    }

    public void setDiagnosisDetail(String diagnosisDetail) {
        this.diagnosisDetail = diagnosisDetail;
    }

    public String getDiagnosisEvidence() {
        return diagnosisEvidence;
    }

    public void setDiagnosisEvidence(String diagnosisEvidence) {
        this.diagnosisEvidence = diagnosisEvidence;
    }

    public String getRepairAction() {
        return repairAction;
    }

    public void setRepairAction(String repairAction) {
        this.repairAction = repairAction;
    }

    public Boolean getRepairable() {
        return repairable;
    }

    public void setRepairable(Boolean repairable) {
        this.repairable = repairable;
    }
}
