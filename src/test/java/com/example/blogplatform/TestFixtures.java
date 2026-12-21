package com.example.blogplatform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

/** Creates an isolated mini blog repository for tests. */
public final class TestFixtures {

    private TestFixtures() {
    }

    public static Path createWorkspace(Path base) throws IOException {
        Path root = base.resolve("workspace");
        Files.createDirectories(root.resolve("content/posts/2025"));
        Files.createDirectories(root.resolve("images"));
        Files.createDirectories(root.resolve("app"));
        Files.createDirectories(root.resolve("shared"));
        Files.createDirectories(root.resolve(".idea"));
        Files.writeString(root.resolve("deploy.sh"), "#!/bin/bash\necho deploy-fixture\n", StandardCharsets.UTF_8);
        root.resolve("deploy.sh").toFile().setExecutable(true);
        Files.writeString(root.resolve("blog.config.ts"), "export default { title: '测试博客' }\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("image-host.config.json"), "{\"baseURL\":\"https://images.example.com\"}\n", StandardCharsets.UTF_8);

        Files.writeString(root.resolve("content/posts/2025/hello-world.md"), """
                ---
                title: 你好世界
                description: 一篇已经发布的文章。
                date: 2025-08-24 01:16:02
                updated: 2025-08-24 03:27:42
                image: https://images.example.com/images/cover.png
                cover:
                  title: Hello
                  subtitle: 第一篇文章
                  icon: ph:leaf-fill
                  focus: 40
                categories: [代码]
                tags: [Java, 后端]
                recommend: 3
                ---

                ## 标题

                正文内容，引用一张图片：

                ![cover](https://images.example.com/images/cover.png)
                """, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("content/posts/2025/Sring Ai.md"), """
                ---
                title: Spring AI 入门
                date: 2025-08-23 01:16:02
                categories: [代码]
                tags: [AI]
                ---

                正文没有图片。
                """, StandardCharsets.UTF_8);

        // Two tiny valid PNG files (1x1). They are enough for type/dimension detection.
        byte[] png = tinyPng();
        Files.createDirectories(root.resolve("content/novel"));
        Files.writeString(root.resolve("content/novel/2025-08-30-1730.md"), """
                ---
                date: "2025-08-30T17:30:00"
                updated: "2025-08-30T17:30:00"
                location: "郑州"
                content: "昨晚被 oncall 折腾到天亮。"
                ---
                """, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("content/novel/咖啡时光.md"), """
                ---
                title: "咖啡时光"
                description: "今天去了一家新开的咖啡店"
                date: "2025-01-25T14:30:00"
                updated: "2025-01-25T14:30:00"
                mood: "满足"
                weather: "阴天"
                location: "咖啡店"
                tags: ["咖啡", "生活"]
                content: "今天去了一家新开的咖啡店，感觉很棒。"
                ---

                正文段落保留。
                """, StandardCharsets.UTF_8);
        Files.write(root.resolve("images/cover.png"), png);
        Files.write(root.resolve("images/unused.png"), png);
        Files.write(root.resolve("images/truly-unused.png"), png);
        Files.writeString(root.resolve("app/friends.ts"), "export default [{ icon: 'https://images.example.com/images/unused.png' }]\n", StandardCharsets.UTF_8);

        run(root, "git", "init", "-q", "-b", "main");
        run(root, "git", "config", "user.email", "test@example.com");
        run(root, "git", "config", "user.name", "Tester");
        run(root, "git", "add", "-A");
        run(root, "git", "commit", "-qm", "initial");
        return root;
    }

    public static byte[] tinyPng() {
        // Valid 1x1 transparent PNG, so tests need no binary fixture files.
        return Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAFgwJ/lK3Z8wAAAABJRU5ErkJggg==");
    }

    public static void run(Path cwd, String... command) throws IOException {
        try {
            Process process = new ProcessBuilder(List.of(command)).directory(cwd.toFile()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IllegalStateException("Command failed: " + String.join(" ", command) + "\n" + output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    /** Runs a command and returns its stdout, failing the test on a non-zero exit. */
    public static String runCapture(Path cwd, String... command) throws IOException {
        try {
            Process process = new ProcessBuilder(List.of(command)).directory(cwd.toFile()).start();
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IllegalStateException("Command failed: " + String.join(" ", command) + "\n" + stdout + stderr);
            }
            return stdout;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    /** Properties matching a test workspace, used with @DynamicPropertySource. */
    public static void configure(org.springframework.test.context.DynamicPropertyRegistry registry,
                                 Path root, Path base) {
        registry.add("platform.workspace-root", root::toString);
        registry.add("platform.data-dir", () -> base.resolve("data").toString());
        registry.add("platform.admin.password", () -> "Test-Admin-2026!");
        String dbName = "blog-platform-" + java.util.UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        registry.add("platform.deploy.enabled", () -> "true");
        registry.add("platform.deploy.publish-command", () -> "printf 'publish start\\n'; sleep 0.2; printf '发布完成\\n'; exit 0");
        registry.add("platform.deploy.fast-publish-command", () -> "printf 'fast publish start\\n'; sleep 0.2; printf '快速发布完成\\n'; exit 0");
        registry.add("platform.deploy.dry-run-command", () -> "printf 'dry run start\\n'; sleep 0.4; printf '预演通过\\n'; exit 0");
        registry.add("platform.deploy.verify-command", () -> "printf 'verify ok\\n'; exit 0");
        registry.add("platform.deploy.timeout-minutes", () -> "1");
    }
}
