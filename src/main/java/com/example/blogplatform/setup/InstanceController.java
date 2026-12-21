package com.example.blogplatform.setup;

import com.example.blogplatform.config.*;
import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.images.ImageReferenceIndex;
import com.example.blogplatform.publish.PublishService;
import com.example.blogplatform.audit.AuditService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/instance")
public class InstanceController {
    private final PlatformProperties props;
    private final WorkspaceService workspace;
    private final PublishService publish;
    private final ImageReferenceIndex references;
    private final AuditService audit;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    public InstanceController(PlatformProperties props, WorkspaceService workspace, PublishService publish,
                              ImageReferenceIndex references, AuditService audit, ObjectMapper json) {
        this.props=props; this.workspace=workspace; this.publish=publish;
        this.references=references; this.audit=audit; this.json=json;
    }
    public record Settings(String workspaceRoot, String siteUrl, String imageBaseUrl,
                           PlatformProperties.Git git, PlatformProperties.Deploy deploy) {}
    public record TokenRequest(String token) {}
    public record CloneRequest(String repository, String branch) {}

    @GetMapping
    public Map<String,Object> info() {
        return Map.of("configured", workspace.isConfigured(), "warning", workspace.configurationWarning(),
                "settings", new Settings(workspace.isConfigured()?workspace.root().toString():"", props.getSiteUrl(), props.getImageBaseUrl(), props.getGit(), props.getDeploy()),
                "githubConnected", Files.isRegularFile(GitCredentials.tokenFile(workspace)),
                "dataDir", workspace.dataDir().toString());
    }

    @PutMapping
    public synchronized Map<String,Object> save(@RequestBody Settings settings) throws Exception {
        workspace.settingsLock().writeLock().lock();
        try {
        idle();
        if (settings.workspaceRoot()==null || settings.workspaceRoot().isBlank()) throw ApiException.badRequest("WORKSPACE_REQUIRED", "请先选择博客文件夹或连接 GitHub 仓库");
        Path root;
        try { root=Path.of(settings.workspaceRoot()).toRealPath(); }
        catch (Exception e) { throw ApiException.badRequest("WORKSPACE_INVALID", "博客文件夹不存在或无法读取"); }
        if (!Files.isDirectory(root.resolve("content/posts")) || !Files.isDirectory(root.resolve("images")))
            throw ApiException.badRequest("WORKSPACE_LAYOUT", "博客需要包含 content/posts 和 images 文件夹，请选择正确目录");
        if (!Files.exists(root.resolve(".git"))) throw ApiException.badRequest("WORKSPACE_NOT_GIT", "所选目录不是 Git 仓库，请使用 GitHub 连接或选择已克隆的博客");
        Path data=workspace.dataDir().toRealPath();
        if (data.startsWith(root) || root.startsWith(workspace.platformHome()) && !root.startsWith(data.resolve("workspaces")))
            throw ApiException.badRequest("WORKSPACE_OVERLAP", "请选择平台源码和运行数据之外的博客仓库，或使用平台托管的 GitHub 工作区");
        validateUrl(settings.siteUrl(), "博客地址", false);
        validateUrl(settings.imageBaseUrl(), "图床地址", false);
        PlatformProperties.Git git=settings.git()==null?new PlatformProperties.Git():settings.git();
        validateGit(git);
        PlatformProperties.Deploy deploy=settings.deploy()==null?new PlatformProperties.Deploy():settings.deploy();
        if (!Set.of("git","custom").contains(deploy.getMode())) throw ApiException.badRequest("INVALID_MODE", "请选择 Git 推送或自定义发布");
        if (deploy.getTimeoutMinutes()<1 || deploy.getTimeoutMinutes()>120) throw ApiException.badRequest("INVALID_TIMEOUT", "任务超时应在 1 到 120 分钟之间");
        validateUrl(deploy.getHealthUrl(), "线上核验地址", true);
        for (String command : List.of(value(deploy.getPublishCommand()), value(deploy.getFastPublishCommand()), value(deploy.getDryRunCommand()), value(deploy.getVerifyCommand()), value(deploy.getTestCommand()), value(deploy.getBuildCommand()))) {
            if (command.length()>4000 || command.contains("\0")) throw ApiException.badRequest("INVALID_COMMAND", "发布设置过长或包含无效字符");
        }
        if (deploy.isEnabled() && "git".equals(deploy.getMode())) {
            String remotes=run(root, "remote");
            if (Arrays.stream(remotes.split("\\R")).noneMatch(git.getRemoteName()::equals))
                throw ApiException.badRequest("REMOTE_MISSING", "博客没有配置该 Git 远端，请先通过 GitHub 连接仓库");
        }
        PlatformProperties candidate=new PlatformProperties();
        candidate.setSiteUrl(settings.siteUrl()); candidate.setImageBaseUrl(settings.imageBaseUrl());
        candidate.setGit(git); candidate.setDeploy(deploy);
        LocalSettingsStore.save(candidate,root,workspace.dataDir());
        props.setSiteUrl(candidate.getSiteUrl()); props.setImageBaseUrl(candidate.getImageBaseUrl());
        props.setGit(git); props.setDeploy(deploy); workspace.useWorkspace(root); references.invalidate();
        audit.record("admin", "INSTANCE_CONFIGURE", "instance", "保存可视化博客与发布配置");
        return info();
        } finally { workspace.settingsLock().writeLock().unlock(); }
    }

    @PostMapping("/remote")
    public synchronized Map<String,Object> connectRemote(@RequestBody CloneRequest request) throws Exception {
        workspace.settingsLock().writeLock().lock();
        try {
            idle();
            if (!workspace.isConfigured()) throw ApiException.badRequest("SETUP_REQUIRED", "请先保存博客配置，再连接发布仓库");
            String repository=value(request.repository()).strip();
            if(!repository.matches("https://github[.]com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:[.]git)?/?") || repository.contains(".."))
                throw ApiException.badRequest("INVALID_REPOSITORY", "请使用不含令牌的 GitHub HTTPS 仓库地址");
            String remote=props.getGit().getRemoteName();
            String remotes=run(workspace.root(), "remote");
            boolean exists=Arrays.asList(remotes.split("\\R")).contains(remote);
            run(workspace.root(), "remote", exists?"set-url":"add", remote, repository);
            audit.record("admin", "GITHUB_REMOTE", "instance", "连接当前博客的 GitHub 发布仓库");
            return Map.of("connected", true, "repository", repository);
        } finally { workspace.settingsLock().writeLock().unlock(); }
    }

    @GetMapping("/folders")
    public Map<String,Object> folders(@RequestParam(defaultValue="") String path) throws Exception {
        Path base=path.isBlank()?Path.of(System.getProperty("user.home")):Path.of(path);
        try { base=base.toRealPath(); } catch(Exception e) { throw ApiException.badRequest("FOLDER_UNAVAILABLE", "无法打开该文件夹"); }
        List<Map<String,Object>> items=new ArrayList<>();
        try (Stream<Path> children=Files.list(base)) {
            children.filter(Files::isDirectory).filter(p->!p.getFileName().toString().startsWith(".")).sorted().limit(300)
                .forEach(p->items.add(Map.of("name",p.getFileName().toString(),"path",p.toString(),"blog",Files.isDirectory(p.resolve("content/posts")) && Files.isDirectory(p.resolve("images")))));
        } catch(Exception e) { throw ApiException.badRequest("FOLDER_UNAVAILABLE", "没有权限浏览该文件夹"); }
        return Map.of("path",base.toString(),"parent",base.getParent()==null?"":base.getParent().toString(),"items",items);
    }

    @PostMapping("/github")
    public Map<String,Object> connect(@RequestBody TokenRequest request) throws Exception {
        idle();
        if(request.token()==null || request.token().isBlank()) throw ApiException.badRequest("TOKEN_REQUIRED", "请填写 GitHub 访问令牌");
        String token=request.token().strip();
        if(token.length()>1000 || token.contains("\n") || token.contains("\r")) throw ApiException.badRequest("INVALID_TOKEN", "令牌格式不正确");
        JsonNode user=github("/user",token);
        LocalSettingsStore.writePrivate(GitCredentials.tokenFile(workspace),token.getBytes(StandardCharsets.UTF_8));
        return Map.of("connected",true,"login",user.path("login").asText());
    }
    @DeleteMapping("/github")
    public Map<String,Object> disconnect() throws Exception { idle(); Files.deleteIfExists(GitCredentials.tokenFile(workspace)); return Map.of("connected",false); }

    @GetMapping("/github/repos")
    public List<Map<String,String>> repositories() throws Exception {
        String token=token();
        JsonNode repos=github("/user/repos?sort=updated&per_page=100&affiliation=owner,collaborator,organization_member",token);
        List<Map<String,String>> items=new ArrayList<>();
        for(JsonNode repo:repos) items.add(Map.of("name",repo.path("full_name").asText(),"url",repo.path("clone_url").asText(),"branch",repo.path("default_branch").asText("main")));
        return items;
    }

    @PostMapping("/clone")
    public synchronized Map<String,Object> cloneRepository(@RequestBody CloneRequest request) throws Exception {
        idle();
        String repository=value(request.repository()).strip();
        if(!repository.matches("https://github[.]com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:[.]git)?/?") || repository.contains(".."))
            throw ApiException.badRequest("INVALID_REPOSITORY", "请使用 https://github.com/用户名/仓库名 格式的地址");
        String branch=value(request.branch()).isBlank()?"main":request.branch().strip();
        validateRef(branch);
        Path managed=workspace.dataDir().resolve("workspaces"); Files.createDirectories(managed);
        Path root=managed.resolve(UUID.randomUUID().toString());
        try {
            run(null,"clone","--single-branch","--branch",branch,"--",repository,root.toString());
            if (!Files.isDirectory(root.resolve("content/posts"))) throw ApiException.badRequest("WORKSPACE_LAYOUT", "该仓库没有 content/posts 目录，暂不兼容当前文章格式");
            Files.createDirectories(root.resolve("images"));
            return Map.of("workspaceRoot",root.toString(),"branch",branch,"message","博客已克隆，检查配置后点击保存");
        } catch (Exception e) { deleteManaged(root); throw e; }
    }

    @GetMapping("/images")
    public Map<String,Object> imageRepository() throws Exception {
        workspace.settingsLock().readLock().lock();
        try {
            if (!workspace.isConfigured()) return Map.of("independent",false);
            Path images=workspace.imagesDir();
            boolean independent=Files.exists(images.resolve(".git"));
            return Map.of("independent",independent,
                "repository",independent?run(images,"remote","get-url",props.getGit().getImageRemoteName()):"",
                "branch",independent?run(images,"branch","--show-current"):"");
        } finally { workspace.settingsLock().readLock().unlock(); }
    }

    @PostMapping("/images/clone")
    public synchronized Map<String,Object> cloneImages(@RequestBody CloneRequest request) throws Exception {
        workspace.settingsLock().writeLock().lock();
        Path temporary=null;
        try {
            idle();
            if (!workspace.isConfigured()) throw ApiException.badRequest("SETUP_REQUIRED", "请先保存博客配置，再连接独立图床");
            String repository=value(request.repository()).strip();
            if(!repository.matches("https://github[.]com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:[.]git)?/?") || repository.contains(".."))
                throw ApiException.badRequest("INVALID_REPOSITORY", "请使用不含令牌的 GitHub HTTPS 仓库地址");
            String branch=value(request.branch()).isBlank()?"main":request.branch().strip();
            validateRef(branch);
            Path images=workspace.imagesDir();
            requireEmptyImages(images);
            temporary=images.resolveSibling(".images-clone-"+UUID.randomUUID());
            run(null,"clone","--single-branch","--branch",branch,"--",repository,temporary.toString());
            // Recheck before replacing the empty directory; never replace existing pictures.
            requireEmptyImages(images);
            Files.deleteIfExists(images);
            try { Files.move(temporary,images); }
            catch(Exception e) { Files.createDirectories(images); throw e; }
            temporary=null;
            references.invalidate();
            audit.record("admin", "IMAGE_REPOSITORY_CLONE", "instance", "连接独立图床仓库");
            return Map.of("repository",repository,"branch",branch,"message","图床已连接。请勾选图片独立同步，检查分支并保存配置。");
        } finally {
            if(temporary!=null) deleteManaged(temporary);
            workspace.settingsLock().writeLock().unlock();
        }
    }
    private void requireEmptyImages(Path images) throws Exception {
        if(Files.isSymbolicLink(images) || !images.normalize().startsWith(workspace.root()))
            throw ApiException.badRequest("IMAGES_NOT_EMPTY", "图床目录不可替换，请选择空的 images 文件夹");
        if(Files.exists(images)) {
            if(!Files.isDirectory(images)) throw ApiException.badRequest("IMAGES_NOT_EMPTY", "images 不是文件夹");
            try(var files=Files.list(images)) {
                if(files.findAny().isPresent()) throw ApiException.conflict("IMAGES_NOT_EMPTY", "images 已有文件或仓库，已保留全部内容。请使用现有图床或另选博客工作区。");
            }
        }
    }

    @PostMapping("/demo")
    public synchronized Map<String,Object> demo() throws Exception {
        idle();
        Path root=workspace.dataDir().resolve("workspaces/demo-"+UUID.randomUUID());
        Files.createDirectories(root.resolve("content/posts")); Files.createDirectories(root.resolve("images"));
        for (String name : List.of("forest", "coast", "dusk")) {
            try (var source = getClass().getResourceAsStream("/demo/images/" + name + ".png")) {
                if (source == null) throw new java.io.IOException("演示图片缺失");
                Files.copy(source, root.resolve("images/" + name + ".png"));
            }
        }
        Files.writeString(root.resolve("content/posts/welcome.md"), "---\ntitle: 欢迎使用博客发布台\ndescription: 在网页中完成连接与发布配置。\ndate: 2026-01-01 12:00:00\nimage: /images/forest.png\ntags: [入门]\n---\n\n你好！这是独立演示工作区，可以放心体验编辑器、草稿和图床。\n\n![山间清晨](/images/forest.png)\n\n![海岸线](/images/coast.png)\n\n![暮色](/images/dusk.png)\n");
        Files.writeString(root.resolve("index.html"), "<!doctype html><html lang='zh-CN'><meta charset='utf-8'><meta name='viewport' content='width=device-width'><title>我的博客</title><style>body{max-width:960px;margin:60px auto;padding:24px;background:#f6f4ee;color:#244d3c;font-family:system-ui}img{width:100%;border-radius:16px}h1{font-size:42px}figure{margin:36px 0}figcaption{padding:12px}</style><h1>把灵感写完，把世界更新。</h1><p>博客发布台 · 图片发布演示</p><figure><img src='images/forest.png' alt='山间清晨'><figcaption>山间清晨 · 原创示例插画</figcaption></figure><figure><img src='images/coast.png' alt='海岸线'><figcaption>海岸线</figcaption></figure><figure><img src='images/dusk.png' alt='暮色'><figcaption>暮色</figcaption></figure><p>这个静态演示页展示图片发布效果。Markdown 内容需由您自己的博客主题渲染。</p></html>");
        run(root,"init","-b","main");
        run(root,"add","-A");
        run(root,"-c","user.name=Blog Platform","-c","user.email=blog-platform@example.invalid","-c","core.hooksPath=/dev/null","-c","commit.gpgsign=false","commit","-qm","Create demo blog");
        return Map.of("workspaceRoot",root.toString(),"branch","main","message","演示空间已创建，保存后即可体验");
    }

    private void idle() { if(publish.state().running()) throw ApiException.conflict("JOB_RUNNING", "请等待当前发布任务结束后再修改配置"); }
    private String token() throws Exception { if(!Files.isRegularFile(GitCredentials.tokenFile(workspace))) throw ApiException.badRequest("GITHUB_NOT_CONNECTED", "请先连接 GitHub"); return Files.readString(GitCredentials.tokenFile(workspace)).strip(); }
    private JsonNode github(String path,String token) throws Exception {
        HttpRequest request=HttpRequest.newBuilder(URI.create("https://api.github.com"+path)).timeout(Duration.ofSeconds(20))
            .header("Authorization","Bearer "+token).header("Accept","application/vnd.github+json").header("User-Agent","Blog-Platform").GET().build();
        HttpResponse<String> result;
        try { result=http.send(request,HttpResponse.BodyHandlers.ofString()); }
        catch(Exception e) { throw ApiException.badRequest("GITHUB_UNREACHABLE", "连接 GitHub 失败，请检查网络后重试"); }
        if(result.statusCode()!=200) throw ApiException.badRequest("GITHUB_AUTH_FAILED", "GitHub 认证失败，请检查令牌有效期和仓库读写权限");
        return json.readTree(result.body());
    }
    String run(Path dir,String... args) throws Exception {
        List<String> command=new ArrayList<>(List.of("git")); command.addAll(List.of(args));
        Path output=Files.createTempFile(workspace.dataDir(),"git-operation-",".log");
        try {
            ProcessBuilder builder=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
            if(dir!=null) builder.directory(dir.toFile());
            GitCredentials.configure(builder,workspace);
            Process process=builder.start();
            if(!process.waitFor(120,TimeUnit.SECONDS)) { process.destroyForcibly(); throw ApiException.badRequest("GIT_TIMEOUT", "Git 操作超时，请检查网络后重试"); }
            if(process.exitValue()!=0) throw ApiException.badRequest("GIT_FAILED", "Git 操作失败，请检查 Git 是否安装、仓库地址、分支和访问权限");
            return Files.readString(output).strip();
        } finally { Files.deleteIfExists(output); }
    }
    private void deleteManaged(Path root) { try(Stream<Path> paths=Files.walk(root)) { for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } catch(Exception ignored) {} }
    private static String value(String s) {return s==null?"":s;}
    private static void validateRef(String ref) { if(ref==null || !ref.matches("[A-Za-z0-9][A-Za-z0-9._/-]*") || ref.contains("..") || ref.contains("//") || ref.endsWith("/")) throw ApiException.badRequest("INVALID_BRANCH", "分支名格式不正确"); }
    private static void validateGit(PlatformProperties.Git git) {
        validateRef(git.getBranch()); validateRef(git.getImageBranch());
        for(String remote:List.of(value(git.getRemoteName()),value(git.getImageRemoteName()))) if(!remote.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) throw ApiException.badRequest("INVALID_REMOTE", "Git 远端名称格式不正确");
        if(value(git.getAuthorName()).isBlank() || value(git.getAuthorEmail()).isBlank() || value(git.getAuthorName()).contains("\n") || value(git.getAuthorEmail()).contains("\n")) throw ApiException.badRequest("INVALID_AUTHOR", "请填写有效的提交者姓名与邮箱");
    }
    private static void validateUrl(String url,String label,boolean optional) {
        if(optional && value(url).isBlank()) return;
        try { URI uri=URI.create(url); if(!Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null || uri.getFragment()!=null) throw new IllegalArgumentException(); }
        catch(Exception e) { throw ApiException.badRequest("INVALID_URL",label+"应为完整的 http 或 https 地址"); }
    }
}
