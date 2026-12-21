package com.example.blogplatform.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class GitServiceTest {

    @TempDir
    Path temp;

    @Test
    void runtimeOnlyFilesAreExcludedFromPendingChanges() {
        for (String path : new String[]{
                ".blog-platform/drafts/a.md", ".blog-platform/trash/x.md", ".blog-platform/db/blog-platform.mv.db"
        }) {
            assertThat(GitService.isPlatformPath(path)).as(path).isTrue();
        }
    }

    @Test
    void blogContentAndCodeRemainPendingChanges() {
        for (String path : new String[]{
                "content/posts/2026/new.md", "images/new.png", "app/pages/novel.vue",
                "deploy.sh", ".gitignore", "nuxt.config.ts"
        }) {
            assertThat(GitService.isPlatformPath(path)).as(path).isFalse();
        }
    }

    @Test
    void reportsLocalCommitsAheadOfOriginMain() throws Exception {
        Path origin = temp.resolve("origin.git");
        Path repo = temp.resolve("repo");
        Files.createDirectories(repo);
        run(temp, "git", "init", "--bare", "-q", origin.toString());
        run(repo, "git", "init", "-q", "-b", "main");
        run(repo, "git", "config", "user.email", "t@example.com");
        run(repo, "git", "config", "user.name", "Tester");
        Files.createDirectories(repo.resolve("content/posts"));
        Files.createDirectories(repo.resolve("images"));
        Files.writeString(repo.resolve("a.txt"), "one\n", StandardCharsets.UTF_8);
        run(repo, "git", "add", "-A");
        run(repo, "git", "commit", "-qm", "init");
        run(repo, "git", "remote", "add", "origin", origin.toString());
        run(repo, "git", "push", "-qu", "origin", "main");
        run(repo, "git", "fetch", "-q", "origin");

        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(repo.toString());
        props.setDataDir(temp.resolve("data").toString());
        WorkspaceService workspace = new WorkspaceService(props);
        workspace.prepare();
        GitService git = new GitService(workspace);
        assertThat(git.unpushedCommits(10)).isEmpty();

        Files.writeString(repo.resolve("a.txt"), "two\n", StandardCharsets.UTF_8);
        run(repo, "git", "add", "-A");
        run(repo, "git", "commit", "-qm", "update article");
        assertThat(git.unpushedCommits(10)).singleElement().asString().contains("update article");
    }

    private static void run(Path cwd, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException(String.join(" ", command) + " failed: " + out);
        }
    }

    @Test
    void snapshotReadsBranchCommitUnstagedAndRenameEntriesInOnePass() throws Exception {
        Path repo = temp.resolve("snapshot-repo");
        Files.createDirectories(repo.resolve("content/posts"));
        Files.createDirectories(repo.resolve("images"));
        Files.writeString(repo.resolve("a.txt"), "one\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("b.txt"), "two\n", StandardCharsets.UTF_8);
        run(repo, "git", "init", "-q", "-b", "main");
        run(repo, "git", "config", "user.email", "t@example.com");
        run(repo, "git", "config", "user.name", "Tester");
        run(repo, "git", "add", "-A");
        run(repo, "git", "commit", "-qm", "init");

        Files.writeString(repo.resolve("a.txt"), "changed\n", StandardCharsets.UTF_8);
        run(repo, "git", "mv", "b.txt", "c.txt");
        Files.writeString(repo.resolve("new.txt"), "new\n", StandardCharsets.UTF_8);

        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(repo.toString());
        props.setDataDir(temp.resolve("snapshot-data").toString());
        WorkspaceService workspace = new WorkspaceService(props);
        workspace.prepare();
        GitService git = new GitService(workspace);

        GitService.Snapshot snapshot = git.snapshot();
        assertThat(snapshot.repository()).isTrue();
        assertThat(snapshot.branch()).isEqualTo("main");
        assertThat(snapshot.commit()).matches("[0-9a-f]{40}");
        assertThat(snapshot.shortCommit()).hasSize(10);

        assertThat(snapshot.changesByPath())
                .containsOnlyKeys("a.txt", "c.txt", "new.txt");
        assertThat(snapshot.changesByPath().get("a.txt").status()).isEqualTo("M");
        assertThat(snapshot.changesByPath().get("c.txt").status()).isEqualTo("R");
        assertThat(snapshot.changesByPath().get("new.txt").status()).isEqualTo("??");
    }

    @Test
    void snapshotOfNonRepositoryIsEmpty() throws Exception {
        Path root = temp.resolve("no-git");
        Files.createDirectories(root.resolve("content/posts"));
        Files.createDirectories(root.resolve("images"));
        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(root.toString());
        props.setDataDir(temp.resolve("no-git-data").toString());
        WorkspaceService workspace = new WorkspaceService(props);
        workspace.prepare();
        GitService.Snapshot snapshot = new GitService(workspace).snapshot();
        assertThat(snapshot.repository()).isFalse();
        assertThat(snapshot.branch()).isEmpty();
        assertThat(snapshot.commit()).isEmpty();
        assertThat(snapshot.changes()).isEmpty();
    }

    @Test
    void configuredDataDirectoryInsideWorkspaceIsExcludedFromPendingChanges() throws Exception {
        Path repo = temp.resolve("blog-with-data");
        Files.createDirectories(repo.resolve("content/posts"));
        Files.createDirectories(repo.resolve("images"));
        Files.createDirectories(repo.resolve("opsdata/drafts"));
        Files.writeString(repo.resolve("README.md"), "blog\n", StandardCharsets.UTF_8);
        run(repo, "git", "init", "-q", "-b", "main");
        run(repo, "git", "config", "user.email", "t@example.com");
        run(repo, "git", "config", "user.name", "Tester");
        run(repo, "git", "add", "-A");
        run(repo, "git", "commit", "-qm", "init");
        Files.writeString(repo.resolve("opsdata/drafts/wip.md"), "draft", StandardCharsets.UTF_8);

        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(repo.toString());
        props.setDataDir(repo.resolve("opsdata").toString());
        WorkspaceService workspace = new WorkspaceService(props);
        GitService git = new GitService(workspace);
        assertThat(git.status()).noneMatch(change -> change.path().startsWith("opsdata/"));
    }
}
