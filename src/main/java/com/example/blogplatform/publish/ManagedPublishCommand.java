package com.example.blogplatform.publish;

import com.example.blogplatform.config.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Captures source once, checks it in a separate build clone, and pushes only that revision. */
public final class ManagedPublishCommand {
    private ManagedPublishCommand() {}
    private static String quote(String value) { return "'" + value.replace("'", "'\"'\"'") + "'"; }
    public static String prepare(String type, WorkspaceService workspace) throws Exception {
        workspace.settingsLock().writeLock().lock();
        try { return prepareLocked(type, workspace); }
        finally { workspace.settingsLock().writeLock().unlock(); }
    }
    private static String prepareLocked(String type, WorkspaceService workspace) throws Exception {
        var props=workspace.properties(); var deploy=props.getDeploy(); var git=props.getGit();
        if ("VERIFY".equals(type)) {
            if (deploy.getHealthUrl()==null || deploy.getHealthUrl().isBlank()) throw new IOException("请先在连接与配置中填写线上检查地址");
            return "curl --fail --silent --show-error --location --max-time 30 --output /dev/null " + quote(deploy.getHealthUrl()) + " && printf '%s\\n' '站点可访问；此检查不证明新版本已完成部署。'";
        }
        Path source=workspace.root();
        String branch=run(workspace,source,"symbolic-ref","--short","HEAD").strip();
        if (!branch.equals(git.getBranch())) throw new IOException("当前分支与发布分支不一致，请在连接与配置中选择当前分支");
        String head=run(workspace,source,"rev-parse","HEAD").strip();
        String remote=run(workspace,source,"remote","get-url",git.getRemoteName()).strip();
        // Credentials belong in the private credential file, never in a Git remote or job log.
        if (remote.matches("https?://[^/]*@.*")) throw new IOException("远端地址中不能包含密码或令牌，请使用 GitHub 连接功能");
        Path snapshot=Files.createTempDirectory(workspace.releasesDir(),"snapshot-");
        Path build=Files.createTempDirectory(workspace.releasesDir(),"build-");
        try {
            run(workspace,null,"clone","--quiet","--no-hardlinks","--no-checkout","--",source.toString(),snapshot.toString());
            run(workspace,snapshot,"read-tree","HEAD");
            String paths=run(workspace,source,"ls-files","--cached","--others","--exclude-standard","-z");
            for(String name:paths.split("\0")) {
                if(name.isEmpty()) continue;
                Path from=source.resolve(name).normalize(), to=snapshot.resolve(name).normalize();
                if(!from.startsWith(source) || !to.startsWith(snapshot) || name.startsWith(".git/")) throw new IOException("工作区路径无效");
                if(!Files.exists(from,LinkOption.NOFOLLOW_LINKS)) continue;
                Path real=from.toRealPath();
                if(!real.startsWith(source.toRealPath()) || Files.isSymbolicLink(from)) throw new IOException("发布快照不支持符号链接："+name);
                if(Files.isRegularFile(from)) { Files.createDirectories(to.getParent()); Files.copy(from,to,StandardCopyOption.COPY_ATTRIBUTES); }
                else if(Files.isDirectory(from)) throw new IOException("Git 子模块请使用自定义发布模式");
            }
            run(workspace,snapshot,"remote","set-url","origin",remote);
            String script="""
                    set -eu
                    cleanup() { rm -rf -- "$SNAPSHOT" "$BUILD_WORKTREE"; rm -f -- "$0"; }
                    trap cleanup EXIT
                    cd "$SNAPSHOT"
                    git -c core.hooksPath=/dev/null add -A
                    if ! git diff --cached --quiet; then
                      git -c core.hooksPath=/dev/null -c commit.gpgsign=false commit --quiet -m 'Publish from Blog Platform'
                    fi
                    REVISION=$(git rev-parse HEAD)
                    export BLOG_REVISION="$REVISION"
                    git -c core.hooksPath=/dev/null clone --quiet --no-hardlinks --no-checkout -- "$SNAPSHOT" "$BUILD_WORKTREE"
                    cd "$BUILD_WORKTREE"
                    git -c core.hooksPath=/dev/null checkout --quiet --detach "$REVISION"
                    git remote set-url origin "$(git -C "$SNAPSHOT" remote get-url origin)"
                    printf '%s\\n' '已捕获发布快照，开始检查。'
                    if [ -n "$TEST_COMMAND" ]; then /bin/sh -c "$TEST_COMMAND"; fi
                    if [ "$JOB_TYPE" != FAST_PUBLISH ] && [ -n "$BUILD_COMMAND" ]; then /bin/sh -c "$BUILD_COMMAND"; fi
                    if [ "$JOB_TYPE" = DRY_RUN ]; then printf '%s\\n' '隔离构建检查通过，未推送。'; exit 0; fi
                    git -C "$SNAPSHOT" -c core.hooksPath=/dev/null push origin "$REVISION:refs/heads/$TARGET_BRANCH"
                    printf '%s\\n' '快照已推送，托管平台将按仓库配置执行部署。'
                    cd "$SOURCE"
                    if [ "$(git symbolic-ref --short HEAD)" = "$TARGET_BRANCH" ] && [ "$(git rev-parse HEAD)" = "$SOURCE_HEAD" ]; then
                      git fetch --quiet "$SNAPSHOT" "$REVISION"
                      git update-ref "refs/heads/$TARGET_BRANCH" "$REVISION" "$SOURCE_HEAD"
                      git reset --mixed --quiet "$REVISION"
                      git fetch --quiet "$TARGET_REMOTE" "$TARGET_BRANCH" || true
                    else
                      printf '%s\\n' '源仓库分支已改变，已保留原状。请重新连接仓库后继续编辑。'
                    fi
                    """;
            String prefix="SNAPSHOT="+quote(snapshot.toString())+"\nBUILD_WORKTREE="+quote(build.toString())+"\nSOURCE="+quote(source.toString())+"\nSOURCE_HEAD="+quote(head)+"\nTARGET_BRANCH="+quote(branch)+"\nTARGET_REMOTE="+quote(git.getRemoteName())+"\nJOB_TYPE="+quote(type)+"\nTEST_COMMAND="+quote(Objects.toString(deploy.getTestCommand(),""))+"\nBUILD_COMMAND="+quote(Objects.toString(deploy.getBuildCommand(),""))+"\nexport GIT_AUTHOR_NAME="+quote(git.getAuthorName())+"\nexport GIT_AUTHOR_EMAIL="+quote(git.getAuthorEmail())+"\nexport GIT_COMMITTER_NAME=\"$GIT_AUTHOR_NAME\"\nexport GIT_COMMITTER_EMAIL=\"$GIT_AUTHOR_EMAIL\"\n";
            Path file=snapshot.resolveSibling(snapshot.getFileName()+".sh");
            LocalSettingsStore.writePrivate(file,(prefix+script+"\n").getBytes(StandardCharsets.UTF_8));
            return "/bin/bash "+quote(file.toString());
        } catch(Exception e) { delete(snapshot); delete(build); throw e; }
    }
    private static String run(WorkspaceService workspace,Path root,String...args) throws Exception {
        List<String> command=new ArrayList<>(List.of("git")); command.addAll(List.of(args));
        Path out=Files.createTempFile(workspace.logsDir(),"snapshot-git-",".tmp");
        try {
            ProcessBuilder builder=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile());
            if(root!=null) builder.directory(root.toFile());
            GitCredentials.configure(builder,workspace); Process p=builder.start();
            if(!p.waitFor(120,TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("创建发布快照超时"); }
            if(p.exitValue()!=0) throw new IOException("无法创建发布快照，请检查仓库、分支和访问权限");
            return Files.readString(out);
        } finally { Files.deleteIfExists(out); }
    }
    static void delete(Path root) { try(var paths=Files.walk(root)) { for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } catch(IOException ignored) {} }
}
