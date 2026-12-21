package com.example.blogplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * All instance-specific settings. Git operations use the credentials configured
 * in the local Git client or the instance private credential store.
 */
@ConfigurationProperties(prefix = "platform")
public class PlatformProperties {

    /** Optional explicit blog workspace root. Empty means auto-detect (workspace-path.txt, sibling blog/, current dir ancestors). */
    private String workspaceRoot = "";

    /** Optional data directory. Empty means {@code <blog-platform>/data} — outside the blog repository. */
    private String dataDir = "";

    /** Optional JDBC URL override, mainly for tests. Empty means embedded H2 under the data directory. */
    private String databaseUrl = "";

    private String siteUrl = "https://blog.example.com";

    private String imageBaseUrl = "https://images.example.com";

    private Git git = new Git();

    private Admin admin = new Admin();

    private Deploy deploy = new Deploy();

    private Upload upload = new Upload();

    public static class Admin {
        private String username = "admin";
        private String password = "";
        private String displayName = "管理员";

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public String getDisplayName() {
            return displayName;
        }

        public void setDisplayName(String displayName) {
            this.displayName = displayName;
        }
    }

    public static class Git {
        private String remoteName = "origin";
        private String branch = "main";
        private String imageRemoteName = "origin";
        private String imageBranch = "main";
        private boolean imageSyncEnabled;
        private String authorName = "Blog Platform";
        private String authorEmail = "blog-platform@example.invalid";

        public String getRemoteName() { return remoteName; }
        public void setRemoteName(String remoteName) { this.remoteName = remoteName; }
        public String getBranch() { return branch; }
        public void setBranch(String branch) { this.branch = branch; }
        public String getImageRemoteName() { return imageRemoteName; }
        public void setImageRemoteName(String imageRemoteName) { this.imageRemoteName = imageRemoteName; }
        public String getImageBranch() { return imageBranch; }
        public void setImageBranch(String imageBranch) { this.imageBranch = imageBranch; }
        public boolean isImageSyncEnabled() { return imageSyncEnabled; }
        public void setImageSyncEnabled(boolean imageSyncEnabled) { this.imageSyncEnabled = imageSyncEnabled; }
        public String getAuthorName() { return authorName; }
        public void setAuthorName(String authorName) { this.authorName = authorName; }
        public String getAuthorEmail() { return authorEmail; }
        public void setAuthorEmail(String authorEmail) { this.authorEmail = authorEmail; }
    }

    public static class Deploy {
        /** Full production release: tests, builds, pushes and waits for the online site. */
        private String publishCommand = "./deploy.sh";

        /** Fast release for content-only changes: tests, pushes, and waits for the full online verification while skipping the duplicate local build. */
        private String fastPublishCommand = "./deploy.sh --fast";

        /** Isolated dry-run build: tests and builds, never pushes. */
        private String dryRunCommand = "./deploy.sh --dry-run";

        /** Read-only verification that the online site runs the latest pushed commit. */
        private String verifyCommand = "./deploy.sh --verify";

        private String mode = "custom";
        private String testCommand = "";
        private String buildCommand = "";
        private String healthUrl = "";
        public String getMode() { return mode; }
        public void setMode(String value) { mode = value; }
        public String getTestCommand() { return testCommand; }
        public void setTestCommand(String value) { testCommand = value; }
        public String getBuildCommand() { return buildCommand; }
        public void setBuildCommand(String value) { buildCommand = value; }
        public String getHealthUrl() { return healthUrl; }
        public void setHealthUrl(String value) { healthUrl = value; }
        private int timeoutMinutes = 30;

        private boolean enabled;

        /** When a publish/verify job fails with a repairable diagnosis, automatically run the safe repair step. */
        private boolean autoRepair;

        /** Maximum number of consecutive automatic repair attempts for one failed job. */
        private int autoRepairMaxAttempts = 2;

        public String getPublishCommand() {
            return publishCommand;
        }

        public void setPublishCommand(String publishCommand) {
            this.publishCommand = publishCommand;
        }

        public String getFastPublishCommand() {
            return fastPublishCommand;
        }

        public void setFastPublishCommand(String fastPublishCommand) {
            this.fastPublishCommand = fastPublishCommand;
        }

        public String getDryRunCommand() {
            return dryRunCommand;
        }

        public void setDryRunCommand(String dryRunCommand) {
            this.dryRunCommand = dryRunCommand;
        }

        public String getVerifyCommand() {
            return verifyCommand;
        }

        public void setVerifyCommand(String verifyCommand) {
            this.verifyCommand = verifyCommand;
        }

        public int getTimeoutMinutes() {
            return timeoutMinutes;
        }

        public void setTimeoutMinutes(int timeoutMinutes) {
            this.timeoutMinutes = timeoutMinutes;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAutoRepair() {
            return autoRepair;
        }

        public void setAutoRepair(boolean autoRepair) {
            this.autoRepair = autoRepair;
        }

        public int getAutoRepairMaxAttempts() {
            return autoRepairMaxAttempts;
        }

        public void setAutoRepairMaxAttempts(int autoRepairMaxAttempts) {
            this.autoRepairMaxAttempts = autoRepairMaxAttempts;
        }
    }

    public static class Upload {
        private long maxFileSizeBytes = 50L * 1024 * 1024;

        public long getMaxFileSizeBytes() {
            return maxFileSizeBytes;
        }

        public void setMaxFileSizeBytes(long maxFileSizeBytes) {
            this.maxFileSizeBytes = maxFileSizeBytes;
        }
    }

    public String getWorkspaceRoot() {
        return workspaceRoot;
    }

    public void setWorkspaceRoot(String workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public String getDatabaseUrl() {
        return databaseUrl;
    }

    public void setDatabaseUrl(String databaseUrl) {
        this.databaseUrl = databaseUrl;
    }

    public String getSiteUrl() {
        return siteUrl;
    }

    public void setSiteUrl(String siteUrl) {
        this.siteUrl = siteUrl;
    }

    public String getImageBaseUrl() {
        return imageBaseUrl;
    }

    public void setImageBaseUrl(String imageBaseUrl) {
        this.imageBaseUrl = imageBaseUrl;
    }

    public Admin getAdmin() {
        return admin;
    }

    public void setAdmin(Admin admin) {
        this.admin = admin;
    }

    public Git getGit() {
        return git;
    }

    public void setGit(Git git) {
        this.git = git;
    }

    public Deploy getDeploy() {
        return deploy;
    }

    public void setDeploy(Deploy deploy) {
        this.deploy = deploy;
    }

    public Upload getUpload() {
        return upload;
    }

    public void setUpload(Upload upload) {
        this.upload = upload;
    }
}
