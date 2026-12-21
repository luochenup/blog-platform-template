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
 * repository. A workspace can be selected in the browser after first login,
 * or supplied by advanced host configuration.
 */
@Component
public class WorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceService.class);

    private final PlatformProperties properties;
    private final Path platformHome;
    private volatile Path root;
    private final Path dataDir;
    private final java.util.concurrent.locks.ReentrantReadWriteLock settingsLock = new java.util.concurrent.locks.ReentrantReadWriteLock(true);
    private String configurationWarning = "";
    private final Path releasesDir;
    private final Path logsDir;

    public WorkspaceService(PlatformProperties properties) {
        this.properties = properties;
        this.platformHome = resolvePlatformHome();
        this.dataDir = resolveDataDir(properties.getDataDir(), platformHome);
        try { LocalSettingsStore.load(properties, dataDir); }
        catch (IllegalStateException e) { configurationWarning = "已保存的配置无法读取，请在网页中重新保存配置。"; properties.setWorkspaceRoot(""); log.warn("Saved instance configuration could not be read"); }
        this.root = resolveRoot(properties.getWorkspaceRoot(), platformHome);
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
            return null;
        }
        candidate = candidate.toAbsolutePath().normalize();
        if (!Files.isDirectory(candidate)) {
            return null;
        }
        if (!looksLikeBlogWorkspace(candidate)) {
            return null;
        }
        return candidate;
    }

    private static boolean looksLikeBlogWorkspace(Path candidate) {
        return Files.isDirectory(candidate.resolve("content").resolve("posts"))
                && Files.isDirectory(candidate.resolve("images"));
    }

    @PostConstruct
    public void prepare() {
        if (root != null && !looksLikeBlogWorkspace(root)) {
            throw new IllegalStateException("博客工作区无效（缺少 content/posts 或 images）：" + root);
        }
        try {
            migrateLegacyContent();
            Files.createDirectories(draftsDir());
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
        return root == null ? dataDir.resolve("unconfigured") : root;
    }

    public boolean isConfigured() { return root != null; }

    public java.util.concurrent.locks.ReentrantReadWriteLock settingsLock() { return settingsLock; }

    public String configurationWarning() { return configurationWarning; }

    public Path contentDataDir() {
        String id = root == null ? "unconfigured" : java.util.UUID.nameUUIDFromBytes(root.toString().getBytes(StandardCharsets.UTF_8)).toString();
        return dataDir.resolve("blogs").resolve(id);
    }

    private void migrateLegacyContent() throws IOException {
        if (root == null) return;
        Files.createDirectories(contentDataDir());
        for (String name : java.util.List.of("drafts", "imports")) {
            Path legacy = dataDir.resolve(name), scoped = contentDataDir().resolve(name);
            if (Files.isDirectory(legacy) && !Files.exists(scoped)) Files.move(legacy, scoped);
        }
    }

    public synchronized void useWorkspace(Path selected) {
        root = selected.toAbsolutePath().normalize();
        properties.setWorkspaceRoot(root.toString());
        configurationWarning = "";
    }

    public Path dataDir() {
        return dataDir;
    }

    public Path postsDir() {
        return root().resolve("content/posts");
    }

    public Path draftsDir() {
        return contentDataDir().resolve("drafts");
    }

    public Path imagesDir() {
        return root().resolve("images");
    }

    /** 说说 / 生活手记 (Nuxt Content collection "novel") live in content/novel. */
    public Path momentsDir() {
        return root().resolve("content").resolve("novel");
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
        return root().relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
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
