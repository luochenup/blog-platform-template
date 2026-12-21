package com.example.blogplatform.publish;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.config.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

class ManagedPublishCommandTest {
    @TempDir Path temp;
    WorkspaceService workspace; Path root; Path remote;
    @BeforeEach void setup() throws Exception {
        root=TestFixtures.createWorkspace(temp);
        remote=temp.resolve("remote.git"); TestFixtures.run(temp,"git","init","--bare",remote.toString());
        TestFixtures.run(root,"git","remote","add","origin",remote.toString()); TestFixtures.run(root,"git","push","-u","origin","main");
        PlatformProperties props=new PlatformProperties(); props.setWorkspaceRoot(root.toString()); props.setDataDir(temp.resolve("data").toString()); props.getDeploy().setMode("git");
        workspace=new WorkspaceService(props); workspace.prepare();
        Files.writeString(root.resolve("content/posts/new.md"),"hello snapshot");
    }
    int execute(String command) throws Exception {
        Process p=new ProcessBuilder("/bin/bash","-c",command).directory(root.toFile()).redirectErrorStream(true).redirectOutput(temp.resolve("job.log").toFile()).start();
        assertThat(p.waitFor(20,TimeUnit.SECONDS)).isTrue(); return p.exitValue();
    }
    String revision(Path dir) throws Exception { Process p=new ProcessBuilder("git","-C",dir.toString(),"rev-parse","refs/heads/main").start(); String s=new String(p.getInputStream().readAllBytes()).strip(); assertThat(p.waitFor()).isZero(); return s; }
    @Test void successfulPublishPushesCheckedSnapshotAndPreservesConcurrentEdits() throws Exception {
        String command=ManagedPublishCommand.prepare("PUBLISH",workspace);
        Files.writeString(root.resolve("content/posts/new.md"),"edited during build");
        assertThat(execute(command)).withFailMessage(Files.readString(temp.resolve("job.log"))).isZero();
        assertThat(revision(remote)).isEqualTo(revision(root));
        assertThat(Files.readString(root.resolve("content/posts/new.md"))).isEqualTo("edited during build");
        Process show=new ProcessBuilder("git","-C",remote.toString(),"show","main:content/posts/new.md").start();
        assertThat(new String(show.getInputStream().readAllBytes())).isEqualTo("hello snapshot");
    }
    @Test void failedBuildDoesNotPushOrAlterSource() throws Exception {
        String before=revision(remote); workspace.properties().getDeploy().setBuildCommand("exit 12");
        assertThat(execute(ManagedPublishCommand.prepare("PUBLISH",workspace))).isEqualTo(12);
        assertThat(revision(remote)).isEqualTo(before); assertThat(revision(root)).isEqualTo(before);
    }
    @Test void dryRunDoesNotPushOrCommitSource() throws Exception {
        String before=revision(remote); workspace.properties().getDeploy().setBuildCommand("test -f content/posts/new.md");
        assertThat(execute(ManagedPublishCommand.prepare("DRY_RUN",workspace))).isZero();
        assertThat(revision(remote)).isEqualTo(before); assertThat(revision(root)).isEqualTo(before);
    }
    @Test void wrongBranchIsRejectedBeforePublishing() {
        workspace.properties().getGit().setBranch("production");
        assertThatThrownBy(()->ManagedPublishCommand.prepare("PUBLISH",workspace)).hasMessageContaining("分支");
    }
    @Test void trackedIgnoredFilesRemainInThePublishedSnapshot() throws Exception {
        Files.writeString(root.resolve(".gitignore"),"retained.txt\n");
        Files.writeString(root.resolve("retained.txt"),"keep tracked content");
        TestFixtures.run(root,"git","add",".gitignore");TestFixtures.run(root,"git","add","-f","retained.txt");TestFixtures.run(root,"git","commit","-qm","track ignored file");
        assertThat(execute(ManagedPublishCommand.prepare("PUBLISH",workspace))).isZero();
        Process show=new ProcessBuilder("git","-C",remote.toString(),"show","main:retained.txt").start();
        assertThat(new String(show.getInputStream().readAllBytes())).isEqualTo("keep tracked content");
    }

    @Test void generatedTrackedFilesAndBuildCommitsNeverEnterPublishedSource() throws Exception {
        Path generated=root.resolve("weather.json");
        Files.writeString(generated,"source data");
        TestFixtures.run(root,"git","add","weather.json"); TestFixtures.run(root,"git","commit","-qm","track data");
        workspace.properties().getDeploy().setTestCommand("test \"$BLOG_REVISION\" = \"$(git rev-parse HEAD)\"");
        workspace.properties().getDeploy().setBuildCommand("test $(git remote get-url origin) = '"+remote+"' && printf generated > weather.json && git add weather.json && git -c commit.gpgsign=false commit -qm generated");
        assertThat(execute(ManagedPublishCommand.prepare("PUBLISH",workspace))).withFailMessage(Files.readString(temp.resolve("job.log"))).isZero();
        assertThat(revision(remote)).isEqualTo(revision(root));
        assertThat(Files.readString(generated)).isEqualTo("source data");
        Process show=new ProcessBuilder("git","-C",remote.toString(),"show","main:weather.json").start();
        assertThat(new String(show.getInputStream().readAllBytes())).isEqualTo("source data");
        assertThat(show.waitFor()).isZero();
        try(var dirs=Files.list(workspace.releasesDir())) { assertThat(dirs.toList()).isEmpty(); }
    }

}
