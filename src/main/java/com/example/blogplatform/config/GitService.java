package com.example.blogplatform.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Small, read-only wrapper around git. Never mutates the repository; all writes
 * and pushes are delegated to the existing deploy.sh pipeline.
 */
@Service
public class GitService {

    private static final Logger log = LoggerFactory.getLogger(GitService.class);

    /**
     * Legacy local-only paths from the old in-repo layout. The standalone
     * platform keeps its data outside the blog repository, but if a data
     * directory is explicitly configured inside the workspace it is excluded
     * dynamically in {@link #status()} as well.
     */
    public static final List<String> NON_CONTENT_EXCLUDED_PATHS = List.of(".blog-platform/");

    private final WorkspaceService workspace;

    public GitService(WorkspaceService workspace) {
        this.workspace = workspace;
    }

    public record GitResult(int exitCode, String stdout, String stderr) {
        public boolean ok() {
            return exitCode == 0;
        }
    }

    public record GitChange(String path, String indexStatus, String worktreeStatus, String status, String kind) {
        public boolean isArticle() {
            return "article".equals(kind);
        }

        public boolean isImage() {
            return "image".equals(kind);
        }

        public boolean isMoment() {
            return "moment".equals(kind);
        }
    }

    /**
     * One Git process yields the current branch, HEAD commit and working-tree changes,
     * so read-heavy pages do not spawn a fresh {@code git} process for every lookup.
     */
    public record Snapshot(boolean repository, String branch, String commit, List<GitChange> changes) {
        public String shortCommit() {
            return commit == null ? "" : (commit.length() > 10 ? commit.substring(0, 10) : commit);
        }

        public Map<String, GitChange> changesByPath() {
            Map<String, GitChange> map = new LinkedHashMap<>();
            for (GitChange change : changes) {
                map.put(change.path(), change);
            }
            return map;
        }
    }

    public GitResult run(String... args) {
        return runWithTimeout(15, args);
    }

    public GitResult runWithTimeout(int timeoutSeconds, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(workspace.root().toString());
        command.addAll(Arrays.asList(args));
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(false);
            GitCredentials.configure(builder, workspace);
            Process process = builder.start();
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new GitResult(-1, "", "git command timed out");
            }
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String err = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            return new GitResult(process.exitValue(), out, err);
        } catch (IOException e) {
            return new GitResult(-1, "", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new GitResult(-1, "", "interrupted");
        }
    }

    public boolean isRepository() {
        return Files.isDirectory(workspace.root().resolve(".git"))
                || Files.isRegularFile(workspace.root().resolve(".git"));
    }

    public String branch() {
        GitResult result = run("rev-parse", "--abbrev-ref", "HEAD");
        return result.ok() ? result.stdout().trim() : "";
    }

    public String currentCommit() {
        GitResult result = run("rev-parse", "HEAD");
        return result.ok() ? result.stdout().trim() : "";
    }

    public String shortCommit() {
        String commit = currentCommit();
        return commit.length() > 10 ? commit.substring(0, 10) : commit;
    }

    /**
     * Reads the authoritative remote branch head without mutating local refs.
     * Returns null when the remote is unreachable or the response is malformed.
     */
    public String remoteBranchHead(String branch) {
        if (!isRepository() || branch == null || !branch.matches("[A-Za-z0-9._/-]+")) {
            return null;
        }
        GitResult result = runWithTimeout(12, "ls-remote", "--heads", remoteName(), "refs/heads/" + branch);
        if (!result.ok() || result.stdout().isBlank()) {
            return null;
        }
        String first = result.stdout().strip().split("\\s+")[0];
        return first.matches("[0-9a-f]{40}") ? first : null;
    }

    /** True when {@code ancestor} is reachable from {@code descendant} in the local repository. */
    public boolean isAncestor(String ancestor, String descendant) {
        if (ancestor == null || descendant == null || ancestor.isBlank() || descendant.isBlank()) {
            return false;
        }
        GitResult result = runWithTimeout(8, "merge-base", "--is-ancestor", ancestor, descendant);
        return result.ok();
    }

    public boolean isTracked(String relativePath) {
        GitResult result = run("ls-files", "--error-unmatch", "--", relativePath);
        return result.ok();
    }

    public List<GitChange> status() {
        return snapshot().changes();
    }

    /**
     * Reads branch, commit and working-tree status in a single {@code git status --porcelain=v2}
     * call. Falls back to an empty snapshot when the workspace is not a repository or the command fails.
     */
    public Snapshot snapshot() {
        if (!isRepository()) {
            return new Snapshot(false, "", "", List.of());
        }
        GitResult result = run("status", "--porcelain=v2", "--branch", "-z", "--untracked-files=all");
        if (!result.ok()) {
            log.warn("git status failed: {}", result.stderr());
            return new Snapshot(true, "", "", List.of());
        }
        String branch = "";
        String commit = "";
        List<GitChange> changes = new ArrayList<>();
        String[] entries = result.stdout().split("\0");
        for (int i = 0; i < entries.length; i++) {
            String entry = entries[i];
            if (entry.isEmpty()) {
                continue;
            }
            if (entry.startsWith("# branch.head ")) {
                String head = entry.substring("# branch.head ".length()).strip();
                branch = "(detached)".equals(head) ? "HEAD" : head;
                continue;
            }
            if (entry.startsWith("# branch.oid ")) {
                String oid = entry.substring("# branch.oid ".length()).strip();
                commit = "(initial)".equals(oid) ? "" : oid;
                continue;
            }
            if (entry.startsWith("#")) {
                continue;
            }
            String xy;
            String path;
            if (entry.startsWith("? ")) {
                xy = "??";
                path = entry.substring(2);
            } else if (entry.startsWith("1 ")) {
                String[] fields = entry.split(" ", 9);
                if (fields.length < 9) {
                    continue;
                }
                xy = fields[1];
                path = fields[8];
            } else if (entry.startsWith("2 ")) {
                String[] fields = entry.split(" ", 10);
                if (fields.length < 10) {
                    continue;
                }
                xy = fields[1];
                path = fields[9];
                // In -z mode a rename/copy entry is followed by the original path.
                i++;
            } else if (entry.startsWith("u ")) {
                String[] fields = entry.split(" ", 11);
                if (fields.length < 11) {
                    continue;
                }
                xy = fields[1];
                path = fields[10];
            } else {
                continue;
            }
            if (xy.length() < 2 || isPlatformPath(path) || isInsideDataDir(path)) {
                continue;
            }
            // Porcelain v2 uses '.' for an unchanged side, while v1 used a space.
            String status = xy.equals("??") ? "??" : xy.replace('.', ' ').trim();
            char index = xy.charAt(0) == '.' ? ' ' : xy.charAt(0);
            char worktree = xy.charAt(1) == '.' ? ' ' : xy.charAt(1);
            changes.add(new GitChange(path, String.valueOf(index), String.valueOf(worktree), status, classify(path)));
        }
        return new Snapshot(true, branch, commit, changes);
    }

    public Map<String, GitChange> statusByPath() {
        Map<String, GitChange> map = new LinkedHashMap<>();
        for (GitChange change : status()) {
            map.put(change.path(), change);
        }
        return map;
    }

    public static boolean isPlatformPath(String path) {
        for (String prefix : NON_CONTENT_EXCLUDED_PATHS) {
            if (prefix.endsWith("/")) {
                if (path.startsWith(prefix)) {
                    return true;
                }
            } else if (path.equals(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** True when an explicitly configured data directory lives inside the blog workspace. */
    private boolean isInsideDataDir(String path) {
        Path dataDir = workspace.dataDir();
        Path root = workspace.root();
        if (!dataDir.startsWith(root) || dataDir.equals(root)) {
            return false;
        }
        String prefix = root.relativize(dataDir).toString().replace('\\', '/');
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    private static String classify(String path) {
        if (path.startsWith("content/posts/") && path.endsWith(".md")) {
            return "article";
        }
        if (path.startsWith("content/novel/") && path.endsWith(".md")) {
            return "moment";
        }
        if (path.startsWith("images/")) {
            return "image";
        }
        return "other";
    }

    /** Returns true when the given root-relative file differs from HEAD or is untracked. */
    public boolean isDirty(String relativePath) {
        GitResult result = run("status", "--porcelain=v1", "--untracked-files=all", "--", relativePath);
        return result.ok() && !result.stdout().isBlank();
    }

    /**
     * Local commits that exist on HEAD but not on the configured remote branch. The publish hook pushes
     * these as part of a release even when the working tree is clean, so the
     * platform treats them as pending "other" changes and requires explicit
     * confirmation before a production release.
     */
    public List<String> unpushedCommits(int limit) {
        if (!isRepository()) {
            return List.of();
        }
        String branch = configuredBranch();
        GitResult result = run("log", "--format=%h%x1f%s", "-n", String.valueOf(Math.max(1, limit)),
                remoteName() + "/" + branch + "..HEAD");
        if (!result.ok() || result.stdout().isBlank()) {
            return List.of();
        }
        List<String> commits = new ArrayList<>();
        for (String line : result.stdout().split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                commits.add(trimmed.replace('\u001f', ' '));
            }
        }
        return commits;
    }

    private String remoteName() {
        String configured = workspace.properties().getGit().getRemoteName();
        return configured == null || !configured.matches("[A-Za-z0-9._-]+") ? "origin" : configured;
    }

    public String configuredBranch() {
        String configured = workspace.properties().getGit().getBranch();
        return configured == null || !configured.matches("[A-Za-z0-9._/-]+") ? "main" : configured;
    }
}
