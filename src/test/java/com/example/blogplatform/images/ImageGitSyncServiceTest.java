package com.example.blogplatform.images;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ImageGitSyncServiceTest {

    @TempDir
    Path temp;

    private Path root;
    private Path imagesDir;
    private Path remoteDir;
    private WorkspaceService workspace;

    @BeforeEach
    void setUp() throws Exception {
        root = temp.resolve("blog");
        imagesDir = root.resolve("images");
        Files.createDirectories(root.resolve("content/posts"));
        Files.createDirectories(imagesDir);
        remoteDir = temp.resolve("remote.git");
        run(temp, "git", "init", "--bare", "-q", "-b", "main", remoteDir.toString());

        Files.writeString(imagesDir.resolve("existing.png"), "old-png", StandardCharsets.UTF_8);
        Files.writeString(imagesDir.resolve("Weather.webp"), "weather-original", StandardCharsets.UTF_8);
        run(imagesDir, "git", "init", "-q", "-b", "main");
        run(imagesDir, "git", "add", "-A");
        run(imagesDir, "git", "-c", "user.name=Seed", "-c", "user.email=seed@example.com",
                "commit", "-qm", "initial");
        run(imagesDir, "git", "remote", "add", "origin", remoteDir.toString());
        run(imagesDir, "git", "push", "-q", "-u", "origin", "main");

        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(root.toString());
        props.setDataDir(temp.resolve("data").toString());
        workspace = new WorkspaceService(props);
        workspace.prepare();
    }

    private Path cloneRemote(String name) throws Exception {
        Path clone = temp.resolve(name);
        run(temp, "git", "clone", "-q", remoteDir.toString(), clone.toString());
        run(clone, "git", "config", "user.name", "PicGo");
        run(clone, "git", "config", "user.email", "picgo@example.com");
        return clone;
    }

    private void commitAndPush(Path clone, String name, String content) throws Exception {
        Files.writeString(clone.resolve(name), content, StandardCharsets.UTF_8);
        run(clone, "git", "add", name);
        run(clone, "git", "commit", "-qm", "PicGo upload " + name);
        run(clone, "git", "push", "-q");
    }

    @Test
    void commitsAndPushesOnlyTouchedImageAndLeavesOtherChangesAlone() throws Exception {
        Files.writeString(imagesDir.resolve("Weather.webp"), "weather-modified", StandardCharsets.UTF_8);
        Files.writeString(imagesDir.resolve("new.png"), "new-png", StandardCharsets.UTF_8);

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        ImageGitSyncService.SyncResult result = service.sync("new.png", "上传图床图片：new.png");

        assertThat(result.synced()).isTrue();
        assertThat(result.commit()).hasSize(40);
        assertThat(remoteFile("main:new.png")).isEqualTo("new-png");
        assertThat(remoteFile("main:Weather.webp")).isEqualTo("weather-original");
        assertThat(runOutput(imagesDir, "git", "log", "-1", "--pretty=%s"))
                .isEqualTo("上传图床图片：new.png");
        assertThat(runOutput(imagesDir, "git", "status", "--porcelain"))
                .contains("M Weather.webp")
                .doesNotContain("new.png");
    }

    @Test
    void commitsModificationAndDeletion() throws Exception {
        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);

        Files.writeString(imagesDir.resolve("existing.png"), "updated-png", StandardCharsets.UTF_8);
        ImageGitSyncService.SyncResult modified = service.sync("existing.png", "修改图床图片：existing.png");
        assertThat(modified.synced()).isTrue();
        assertThat(remoteFile("main:existing.png")).isEqualTo("updated-png");

        Files.delete(imagesDir.resolve("existing.png"));
        ImageGitSyncService.SyncResult deleted = service.sync("existing.png", "删除图床图片：existing.png");
        assertThat(deleted.synced()).isTrue();
        assertThat(remoteHas("existing.png")).isFalse();
        assertThat(runOutput(imagesDir, "git", "status", "--porcelain")).doesNotContain("existing.png");
    }

    @Test
    void commitContainsOnlyTargetEvenWhenOtherFilesAreStaged() throws Exception {
        Files.writeString(imagesDir.resolve("Weather.webp"), "weather-staged-change", StandardCharsets.UTF_8);
        run(imagesDir, "git", "add", "Weather.webp");
        Files.writeString(imagesDir.resolve("new.png"), "fresh", StandardCharsets.UTF_8);

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        assertThat(service.sync("new.png", "上传图床图片：new.png").synced()).isTrue();

        List<String> committed = Arrays.stream(
                        runOutput(remoteDir, "git", "show", "--pretty=format:", "--name-only", "main").split("\\R"))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .toList();
        assertThat(committed).containsExactly("new.png");
        assertThat(remoteFile("main:Weather.webp")).isEqualTo("weather-original");
        assertThat(runOutput(imagesDir, "git", "status", "--porcelain"))
                .contains("M  Weather.webp")
                .doesNotContain("new.png");
    }

    @Test
    void renamesAndPushesOnlyOldAndNewPaths() throws Exception {
        Files.move(imagesDir.resolve("existing.png"), imagesDir.resolve("renamed.png"));
        Files.writeString(imagesDir.resolve("Weather.webp"), "unrelated-dirty-change", StandardCharsets.UTF_8);

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        ImageGitSyncService.SyncResult result = service.syncRename("existing.png", "renamed.png", null);

        assertThat(result.synced()).isTrue();
        assertThat(result.commit()).hasSize(40);
        assertThat(result.message()).contains("已同步图片改名");
        assertThat(remoteHas("existing.png")).isFalse();
        assertThat(remoteFile("main:renamed.png")).isEqualTo("old-png");
        assertThat(remoteFile("main:Weather.webp")).isEqualTo("weather-original");
        assertThat(runOutput(imagesDir, "git", "log", "-1", "--pretty=%s"))
                .contains("重命名图床图片：existing.png → renamed.png");

        List<String> committed = Arrays.stream(runOutput(imagesDir, "git",
                        "diff-tree", "--root", "--no-commit-id", "--name-only", "--no-renames", "-r", "HEAD")
                        .split("\\R"))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .toList();
        assertThat(committed).containsExactlyInAnyOrder("existing.png", "renamed.png");
        assertThat(runOutput(imagesDir, "git", "status", "--porcelain"))
                .contains("M Weather.webp")
                .doesNotContain("renamed.png");
    }

    @Test
    void commitsCaseOnlyRenameWithoutTouchingStagedChanges() throws Exception {
        Files.writeString(imagesDir.resolve("Weather.webp"), "staged-change", StandardCharsets.UTF_8);
        run(imagesDir, "git", "add", "Weather.webp");
        // Java NIO may treat a direct case-only move as a no-op on case-insensitive
        // filesystems, so mirror the service's two-step rename.
        Path tempRename = imagesDir.resolve(".case-rename.tmp");
        Files.move(imagesDir.resolve("existing.png"), tempRename);
        Files.move(tempRename, imagesDir.resolve("Existing.png"));

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        ImageGitSyncService.SyncResult result = service.syncRename("existing.png", "Existing.png", null);

        assertThat(result.synced()).as("sync message: %s", result.message()).isTrue();
        assertThat(remoteHas("existing.png")).isFalse();
        assertThat(remoteFile("main:Existing.png")).isEqualTo("old-png");
        assertThat(remoteFile("main:Weather.webp")).isEqualTo("weather-original");
        assertThat(runOutput(imagesDir, "git", "status", "--porcelain"))
                .contains("M  Weather.webp")
                .doesNotContain("existing.png")
                .doesNotContain("Existing.png");
    }

    @Test
    void commitsRenameOfUntrackedImage() throws Exception {
        Files.writeString(imagesDir.resolve("fresh.png"), "fresh-content", StandardCharsets.UTF_8);
        Files.move(imagesDir.resolve("fresh.png"), imagesDir.resolve("fresh-renamed.png"));

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        ImageGitSyncService.SyncResult result = service.syncRename("fresh.png", "fresh-renamed.png", null);

        assertThat(result.synced()).isTrue();
        assertThat(remoteHas("fresh.png")).isFalse();
        assertThat(remoteFile("main:fresh-renamed.png")).isEqualTo("fresh-content");
        assertThat(runOutput(imagesDir, "git", "status", "--porcelain")).isBlank();
    }

    @Test
    void pullsRemoteImagesUploadedByPicGo() throws Exception {
        Path picgo = cloneRemote("picgo");
        commitAndPush(picgo, "from-picgo.png", "picgo");

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        service.pullIfNeeded();

        assertThat(Files.readString(imagesDir.resolve("from-picgo.png"), StandardCharsets.UTF_8)).isEqualTo("picgo");
        assertThat(runOutput(imagesDir, "git", "rev-parse", "HEAD"))
                .isEqualTo(runOutput(remoteDir, "git", "rev-parse", "main"));
    }

    @Test
    void throttlesRemotePullUntilIntervalElapses() throws Exception {
        Path picgo = cloneRemote("picgo");
        commitAndPush(picgo, "first.png", "1");

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ofMinutes(1));
        service.pullIfNeeded();
        assertThat(imagesDir.resolve("first.png")).exists();

        commitAndPush(picgo, "second.png", "2");
        service.pullIfNeeded();
        assertThat(imagesDir.resolve("second.png")).doesNotExist();

        new ImageGitSyncService(workspace, Duration.ZERO).pullIfNeeded();
        assertThat(imagesDir.resolve("second.png")).exists();
    }

    @Test
    void statusByPathReportsNestedRepositoryState() throws Exception {
        Files.writeString(imagesDir.resolve("Weather.webp"), "dirty", StandardCharsets.UTF_8);
        Files.writeString(imagesDir.resolve("untracked.png"), "new", StandardCharsets.UTF_8);
        Files.delete(imagesDir.resolve("existing.png"));

        Map<String, String> statuses = new ImageGitSyncService(workspace).statusByPath();

        assertThat(statuses)
                .containsEntry("Weather.webp", "M")
                .containsEntry("untracked.png", "??")
                .containsEntry("existing.png", "D");
    }

    @Test
    void mergesDivergedHistoryBeforeCreatingNextCommit() throws Exception {
        Files.writeString(imagesDir.resolve("local-only.png"), "local", StandardCharsets.UTF_8);
        run(imagesDir, "git", "add", "local-only.png");
        run(imagesDir, "git", "-c", "user.name=Local", "-c", "user.email=local@example.com",
                "commit", "-qm", "local pending");

        Path picgo = cloneRemote("picgo");
        commitAndPush(picgo, "remote-only.png", "remote");

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        Files.writeString(imagesDir.resolve("next.png"), "next", StandardCharsets.UTF_8);
        ImageGitSyncService.SyncResult result = service.sync("next.png", "上传图床图片：next.png");

        assertThat(result.synced()).isTrue();
        assertThat(remoteHas("local-only.png")).isTrue();
        assertThat(remoteHas("remote-only.png")).isTrue();
        assertThat(remoteHas("next.png")).isTrue();
    }

    @Test
    void failedFetchKeepsLocalFileAndReturnsFailure() throws Exception {
        run(imagesDir, "git", "remote", "set-url", "origin",
                temp.resolve("missing-remote.git").toString());
        Files.writeString(imagesDir.resolve("offline.png"), "offline", StandardCharsets.UTF_8);

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        ImageGitSyncService.SyncResult result = service.sync("offline.png", "上传图床图片：offline.png");

        assertThat(result.synced()).isFalse();
        assertThat(result.message()).contains("拉取 GitHub 图床失败");
        assertThat(Files.readString(imagesDir.resolve("offline.png"), StandardCharsets.UTF_8)).isEqualTo("offline");
    }

    @Test
    void conflictWithRemoteUpdateFailsWithoutOverwritingLocalFile() throws Exception {
        Path picgo = cloneRemote("picgo");
        Files.writeString(picgo.resolve("Weather.webp"), "remote-weather", StandardCharsets.UTF_8);
        run(picgo, "git", "add", "Weather.webp");
        run(picgo, "git", "commit", "-qm", "remote weather");
        run(picgo, "git", "push", "-q");

        Files.writeString(imagesDir.resolve("Weather.webp"), "local-weather", StandardCharsets.UTF_8);

        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        ImageGitSyncService.SyncResult result = service.sync("Weather.webp", "修改图床图片：Weather.webp");

        assertThat(result.synced()).isFalse();
        assertThat(result.message()).contains("无法合并远程图床更新");
        assertThat(Files.readString(imagesDir.resolve("Weather.webp"), StandardCharsets.UTF_8))
                .isEqualTo("local-weather");
        assertThat(runOutput(imagesDir, "git", "status", "--porcelain")).contains("M Weather.webp");
        assertThat(runExit(imagesDir, "git", "rev-parse", "-q", "--verify", "MERGE_HEAD")).isNotZero();
    }

    @Test
    void rejectsUnsafePaths() throws Exception {
        ImageGitSyncService service = new ImageGitSyncService(workspace, Duration.ZERO);
        assertThat(service.sync("../escape.png", "bad").synced()).isFalse();
        assertThat(service.sync("/absolute.png", "bad").synced()).isFalse();
        assertThat(service.sync("", "bad").synced()).isFalse();
    }

    @Test
    void disabledWhenImagesIsNotItsOwnRepository() throws Exception {
        Path plain = temp.resolve("plain");
        Files.createDirectories(plain.resolve("content/posts"));
        Files.createDirectories(plain.resolve("images"));
        Files.writeString(plain.resolve("images/cover.png"), "cover", StandardCharsets.UTF_8);
        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(plain.toString());
        props.setDataDir(temp.resolve("plain-data").toString());
        WorkspaceService plainWorkspace = new WorkspaceService(props);
        plainWorkspace.prepare();

        ImageGitSyncService service = new ImageGitSyncService(plainWorkspace, Duration.ZERO);

        assertThat(service.isEnabled()).isFalse();
        assertThat(service.statusByPath()).isEmpty();
        ImageGitSyncService.SyncResult result = service.sync("cover.png", "上传图床图片：cover.png");
        assertThat(result.synced()).isFalse();
        assertThat(result.message()).contains("未检测到独立图床 Git 仓库");
        assertThat(plain.resolve("images/cover.png")).exists();
    }

    private String remoteFile(String revSpec) throws Exception {
        return runOutput(remoteDir, "git", "show", revSpec);
    }

    private boolean remoteHas(String path) throws Exception {
        return runExit(remoteDir, "git", "cat-file", "-e", "main:" + path) == 0;
    }

    private static String runOutput(Path cwd, String... command) throws Exception {
        return TestFixtures.runCapture(cwd, command).strip();
    }

    private static void run(Path cwd, String... command) throws Exception {
        TestFixtures.run(cwd, command);
    }

    private static int runExit(Path cwd, String... command) throws Exception {
        Process process = new ProcessBuilder(List.of(command))
                .directory(cwd.toFile())
                .redirectErrorStream(true)
                .start();
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }
}
