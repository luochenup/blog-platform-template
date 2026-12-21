package com.example.blogplatform.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Resolves the external blog workspace and the platform's own data directory.
 * This project is standalone: it never writes runtime data into the blog
 * repository. The workspace must be selected explicitly with
 * {@code PLATFORM_WORKSPACE_ROOT} or {@code workspace-path.txt}.
 */
@Component
public class WorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceService.class);

    private final PlatformProperties properties;
    private final Path platformHome;
    private final Path root;
    private final Path dataDir;
    private final Path postsDir;
    private final Path draftsDir;
    private final Path imagesDir;
    private final Path releasesDir;
    private final Path logsDir;

    public WorkspaceService(PlatformProperties properties) {
        this.properties = properties;
        this.platformHome = resolvePlatformHome();
        this.root = resolveRoot(properties.getWorkspaceRoot(), platformHome);
        this.dataDir = resolveDataDir(properties.getDataDir(), platformHome);
        this.postsDir = root.resolve("content").resolve("posts");
        this.draftsDir = dataDir.resolve("drafts");
        this.imagesDir = root.resolve("images");
        this.releasesDir = dataDir.resolve("releases");
        this.logsDir = dataDir.resolve("logs");
    }

    private static Path resolvePlatformHome() {
        String configured = System.getProperty("platform.home");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
    }

    private static Path resolveDataDir(String configured, Path platformHome) {
        if (configured != null && !configured.isBlank()) {
            Path path = Path.of(configured);
            if (!path.isAbsolute()) {
                path = platformHome.resolve(path);
            }
            return path.toAbsolutePath().normalize();
        }
        // Default: <blog-platform>/data — completely outside the blog repository.
        return platformHome.resolve("data").normalize();
    }

    private static Path resolveRoot(String configured, Path platformHome) {
        Path candidate = null;
        if (configured != null && !configured.isBlank()) {
            candidate = Path.of(configured);
            if (!candidate.isAbsolute()) {
                candidate = platformHome.resolve(candidate);
            }
        } else {
            Path localConfig = platformHome.resolve("workspace-path.txt");
            if (Files.isRegularFile(localConfig)) {
                try {
                    for (String line : Files.readAllLines(localConfig, StandardCharsets.UTF_8)) {
                        String value = line.strip();
                        if (!value.isEmpty() && !value.startsWith("#")) {
                            candidate = Path.of(value);
                            if (!candidate.isAbsolute()) {
                                candidate = platformHome.resolve(candidate);
                            }
                            break;
                        }
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("无法读取工作区配置：" + localConfig, e);
                }
            }
        }
        if (candidate == null) {
            throw new IllegalStateException("未配置博客工作区。请设置 PLATFORM_WORKSPACE_ROOT，指向你自己的博客 Git 仓库；启动不会自动选择或修改其他目录。");
        }
        candidate = candidate.toAbsolutePath().normalize();
        if (!Files.isDirectory(candidate)) {
            throw new IllegalStateException("platform.workspace-root 不存在或不是目录：" + candidate);
        }
        if (!looksLikeBlogWorkspace(candidate)) {
            throw new IllegalStateException("platform.workspace-root 不是受支持的博客工作区（需要 content/posts 与 images）：" + candidate);
        }
        return candidate;
    }

    private static boolean looksLikeBlogWorkspace(Path candidate) {
        return Files.isDirectory(candidate.resolve("content").resolve("posts"))
                && Files.isDirectory(candidate.resolve("images"));
    }

    @PostConstruct
    public void prepare() {
        if (!looksLikeBlogWorkspace(root)) {
            throw new IllegalStateException("博客工作区无效（缺少 content/posts 或 images）：" + root);
        }
        try {
            Files.createDirectories(draftsDir);
            Files.createDirectories(releasesDir);
            Files.createDirectories(logsDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建平台数据目录：" + dataDir, e);
        }
        log.info("Platform home: {}", platformHome);
        log.info("Blog workspace: {}", root);
        log.info("Platform data directory: {}", dataDir);
    }

    public PlatformProperties properties() {
        return properties;
    }

    public Path platformHome() {
        return platformHome;
    }

    public Path root() {
        return root;
    }

    public Path dataDir() {
        return dataDir;
    }

    public Path postsDir() {
        return postsDir;
    }

    public Path draftsDir() {
        return draftsDir;
    }

    public Path imagesDir() {
        return imagesDir;
    }

    /** 说说 / 生活手记 (Nuxt Content collection "novel") live in content/novel. */
    public Path momentsDir() {
        return root.resolve("content").resolve("novel");
    }

    public Path releasesDir() {
        return releasesDir;
    }

    public Path logsDir() {
        return logsDir;
    }

    public Path initialPasswordFile() {
        return dataDir.resolve("initial-admin-password.txt");
    }

    /** Resolves a relative path under the given base, rejecting traversal and absolute paths. */
    public Path resolveInside(Path base, String relative) {
        if (relative == null || relative.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        String normalized = relative.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("\0")) {
            throw new IllegalArgumentException("非法路径");
        }
        Path resolved = base.resolve(normalized).normalize();
        if (!resolved.startsWith(base.normalize())) {
            throw new IllegalArgumentException("非法路径");
        }
        return resolved;
    }

    public String relativeToRoot(Path path) {
        return root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    public String publicUrlForPost(String urlPathWithoutLeadingSlash) {
        String encoded = UriUtils.encodePath(urlPathWithoutLeadingSlash, StandardCharsets.UTF_8);
        return trimTrailingSlash(properties.getSiteUrl()) + "/" + encoded;
    }

    public String displayUrlPath(String urlPathWithoutLeadingSlash) {
        return "/" + urlPathWithoutLeadingSlash;
    }

    public String publicUrlForImage(String relativeToImages) {
        String normalized = relativeToImages.replace('\\', '/');
        String[] segments = normalized.split("/");
        StringBuilder encoded = new StringBuilder();
        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            if (encoded.length() > 0) {
                encoded.append('/');
            }
            encoded.append(UriUtils.encodePathSegment(segment, StandardCharsets.UTF_8));
        }
        return trimTrailingSlash(properties.getImageBaseUrl()) + "/images/" + encoded;
    }

    private static String trimTrailingSlash(String value) {
        if (value == null) {
            return "";
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
