package com.example.blogplatform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end tests for the import center API: analyze → review → commit → history.
 * Uses the same isolated workspace as {@link ApiIntegrationTest}; every test cleans up its files.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ImportApiIntegrationTest {

    @TempDir
    static Path temp;
    static Path root;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        root = TestFixtures.createWorkspace(temp);
        TestFixtures.configure(registry, root, temp);
    }

    @Autowired
    com.example.blogplatform.config.WorkspaceService workspace;
    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;

    private MockHttpSession session;
    private String csrf;

    @BeforeEach
    void reset() throws Exception {
        TestFixtures.run(root, "git", "reset", "--hard", "HEAD");
        TestFixtures.run(root, "git", "clean", "-fd", "--", "content", "images");
        // Remove anything a previous import test wrote into the platform data directory.
        Path data = temp.resolve("data");
        for (String sub : List.of("drafts", "imports")) {
            Path dir = data.resolve(sub);
            if (Files.exists(dir)) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
        }
        login();
    }

    private void login() throws Exception {
        MockHttpSession initial = new MockHttpSession();
        MvcResult me = mvc.perform(get("/api/auth/me").session(initial)).andExpect(status().isOk()).andReturn();
        csrf = mapper.readTree(me.getResponse().getContentAsString()).get("csrfToken").asText();
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .session(initial)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"Test-Admin-2026!\"}"))
                .andExpect(status().isOk()).andReturn();
        session = (MockHttpSession) result.getRequest().getSession(false);
        MvcResult after = mvc.perform(get("/api/auth/me").session(session)).andExpect(status().isOk()).andReturn();
        csrf = mapper.readTree(after.getResponse().getContentAsString()).get("csrfToken").asText();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private MockMultipartFile md(String name, String content) {
        return new MockMultipartFile("files", name, "text/markdown", content.getBytes(StandardCharsets.UTF_8));
    }

    private MockMultipartFile bytes(String name, String contentType, byte[] content) {
        return new MockMultipartFile("files", name, contentType, content);
    }

    private MvcResult analyze(MockMultipartFile... files) throws Exception {
        MockMultipartHttpServletRequestBuilder builder = multipart("/api/imports/analyze");
        for (MockMultipartFile file : files) {
            builder.file(file);
        }
        builder.session(session).header("X-XSRF-TOKEN", csrf);
        return mvc.perform(builder).andExpect(status().isOk()).andReturn();
    }

    private MvcResult commit(String batchId, List<Map<String, Object>> decisions, Map<String, Object> options) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("batchId", batchId);
        body.put("items", decisions);
        if (options != null) {
            body.put("options", options);
        }
        return mvc.perform(post("/api/imports/commit").session(session).header("X-XSRF-TOKEN", csrf)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body))).andReturn();
    }

    private static Map<String, Object> decision(String sourceId) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("sourceId", sourceId);
        map.put("included", true);
        return map;
    }

    // ------------------------------------------------------------------ basic flow

    @Test
    void analyzeAndCommitMarkdownIntoDraftBox() throws Exception {
        String raw = """
                ---
                title: 导入测试文章
                summary: 这是从 Hexo 迁移过来的摘要。
                pubDate: 2026-03-04T08:30:00+08:00
                tags: [Java, 导入]
                categories: 代码
                sticky: true
                aside: [toc]
                ---

                # 导入测试文章

                这是第一段正文，用来测试自动摘要提取。

                ![封面](/images/cover.png)
                """;
        JsonNode plan = json(analyze(md("hello-import.md", raw)));
        String batchId = plan.get("batchId").asText();
        assertThat(batchId).matches("imp-\\d{8}-[0-9a-f]{6}");
        assertThat(plan.at("/summary/total").asInt()).isEqualTo(1);
        assertThat(plan.at("/summary/ready").asInt()).isEqualTo(1);
        JsonNode item = plan.at("/items/0");
        assertThat(item.get("title").asText()).isEqualTo("导入测试文章");
        assertThat(item.get("description").asText()).isEqualTo("这是从 Hexo 迁移过来的摘要。");
        assertThat(item.get("date").asText()).isEqualTo("2026-03-04 08:30:00");
        assertThat(item.get("target").asText()).isEqualTo("draft");
        assertThat(item.get("sourceId").asText()).isNotBlank();
        assertThat(item.get("id").asText()).startsWith("2026/");
        assertThat(item.get("recommend").asInt()).isEqualTo(1);
        assertThat(item.get("categories").toString()).contains("代码");
        assertThat(item.get("tags").toString()).contains("Java");
        assertThat(item.get("body").asText()).doesNotContain("# 导入测试文章");
        assertThat(item.get("body").asText()).contains("这是第一段正文");
        assertThat(item.get("images").size()).isEqualTo(1);
        assertThat(item.at("/images/0/status").asText()).isEqualTo("missing");
        // 分析阶段不得写入博客仓库或草稿箱。
        assertThat(root.resolve("content/posts/2026/hello-import.md")).doesNotExist();
        assertThat(workspace.draftsDir().resolve("2026/hello-import.md")).doesNotExist();

        // 暂存清单存在于平台数据目录。
        assertThat(workspace.contentDataDir().resolve("imports/staging/" + batchId + "/manifest.json")).exists();

        MvcResult committed = commit(batchId, List.of(decision(item.get("sourceId").asText())), null);
        assertThat(committed.getResponse().getStatus()).isEqualTo(200);
        JsonNode result = json(committed);
        assertThat(result.get("total").asInt()).isEqualTo(1);
        assertThat(result.get("imported").asInt()).isEqualTo(1);
        assertThat(result.get("created").asInt()).isEqualTo(1);
        assertThat(result.get("failed").asInt()).isZero();
        JsonNode outcome = result.at("/outcomes/0");
        assertThat(outcome.get("status").asText()).isEqualTo("imported");
        assertThat(outcome.get("target").asText()).isEqualTo("draft");
        assertThat(outcome.get("editUrl").asText()).startsWith("/admin/drafts/edit?key=");
        String id = outcome.get("id").asText();
        Path saved = workspace.draftsDir().resolve("" + id + ".md");
        assertThat(saved).exists();
        String savedText = Files.readString(saved, StandardCharsets.UTF_8);
        assertThat(savedText).contains("title: 导入测试文章").contains("aside:").contains("draft: true")
                .contains("这是第一段正文");
        // 未知字段（aside）保留；source 中已识别别名（summary/pubDate/sticky）不残留。
        assertThat(savedText).doesNotContain("pubDate:").doesNotContain("summary:").doesNotContain("sticky:");

        // 暂存目录已清理；历史可查；重复提交返回 409。
        assertThat(workspace.contentDataDir().resolve("imports/staging/" + batchId)).doesNotExist();
        MvcResult history = mvc.perform(get("/api/imports/history").session(session)).andExpect(status().isOk()).andReturn();
        JsonNode historyJson = json(history);
        assertThat(historyJson.at("/items/0/batchId").asText()).isEqualTo(batchId);
        assertThat(historyJson.at("/items/0/imported").asInt()).isEqualTo(1);

        MvcResult again = commit(batchId, List.of(decision(item.get("sourceId").asText())), null);
        assertThat(again.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(again).get("code").asText()).isEqualTo("IMPORT_ALREADY_COMMITTED");
    }

    @Test
    void analyzeInfersMetadataWithoutFrontmatterAndStripsLeadingH1() throws Exception {
        String raw = """
                # 文件名推断测试

                2026 年的一篇随笔，记录一些生活片段。这里写一段足够长的文字，用于自动摘要的提取与截断测试。

                第二段内容。
                """;
        JsonNode plan = json(analyze(md("2026-05-20-我的随笔.md", raw)));
        JsonNode item = plan.at("/items/0");
        assertThat(item.get("title").asText()).isEqualTo("文件名推断测试");
        assertThat(item.get("date").asText()).isEqualTo("2026-05-20 00:00:00");
        assertThat(item.get("id").asText()).isEqualTo("2026/我的随笔");
        assertThat(item.get("body").asText()).doesNotContain("# 文件名推断测试");
        assertThat(item.get("description").asText()).contains("2026 年的一篇随笔");
        assertThat(item.get("format").asText()).isEqualTo("markdown");
    }

    @Test
    void pastedTextIsAcceptedAndEmptyInputIsRejected() throws Exception {
        MvcResult res = mvc.perform(multipart("/api/imports/analyze")
                .param("text", "# 粘贴的文章\n\n正文内容。").session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk()).andReturn();
        JsonNode plan = json(res);
        assertThat(plan.at("/items/0/title").asText()).isEqualTo("粘贴的文章");
        assertThat(plan.at("/items/0/body").asText()).contains("正文内容");
        String batchId = plan.get("batchId").asText();

        MvcResult empty = mvc.perform(multipart("/api/imports/analyze").session(session).header("X-XSRF-TOKEN", csrf))
                .andReturn();
        assertThat(empty.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(empty).get("code").asText()).isEqualTo("IMPORT_EMPTY");

        MvcResult badOptions = mvc.perform(multipart("/api/imports/analyze")
                .file(md("x.md", "# X\n\nbody"))
                .param("options", "{\"conflict\":\"bogus\"}").session(session).header("X-XSRF-TOKEN", csrf)).andReturn();
        assertThat(badOptions.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(badOptions).get("code").asText()).isEqualTo("IMPORT_BAD_OPTIONS");

        // discard 幂等且清理暂存。
        mvc.perform(post("/api/imports/discard").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"batchId\":\"" + batchId + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.discarded").value(true));
        assertThat(workspace.contentDataDir().resolve("imports/staging/" + batchId)).doesNotExist();
        mvc.perform(post("/api/imports/discard").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"batchId\":\"" + batchId + "\"}"))
                .andExpect(status().isOk());

        // 不存在的批次返回 404。
        MvcResult missing = commit("imp-20260101-abcdef", List.of(decision("s1")), null);
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
        assertThat(json(missing).get("code").asText()).isEqualTo("IMPORT_BATCH_NOT_FOUND");
        // 非法 batchId 返回 400。
        MvcResult badId = commit("../etc/passwd", List.of(decision("s1")), null);
        assertThat(badId.getResponse().getStatus()).isEqualTo(400);
    }

    // ------------------------------------------------------------------ conflicts / batch duplicates

    @Test
    void conflictStrategiesRenameSkipOverwriteAndBatchDuplicates() throws Exception {
        // 目标文章已存在：2025/hello-world 为已发布文章，标题「你好世界」。
        String raw = """
                ---
                title: 冲突测试
                date: 2025-08-24 10:00:00
                ---

                一篇用于冲突测试的正文，内容与已有文章不同，因此不会触发重复提示。
                """;
        // 1) rename：建议 ID 与已有文章相同 -> 自动改名，写入草稿箱。
        String firstId = "2025/hello-world";
        // 让 parser 给出这个 ID：通过 folderPrefix + 标题 slug 控制更稳妥
        String raw2 = """
                ---
                title: hello-world
                date: 2025-08-24 10:00:00
                ---

                这是冲突测试的第二篇正文，确保内容足够长并且不会与其他测试重复。
                """;
        JsonNode plan = json(analyze(md("hello-world.md", raw2)));
        JsonNode item = plan.at("/items/0");
        assertThat(item.get("id").asText()).isEqualTo(firstId);
        assertThat(item.get("conflictState").asText()).isEqualTo("exists");
        assertThat(item.get("existingStatus").asText()).isEqualTo("PUBLISHED");
        assertThat(item.get("existingTitle").asText()).isEqualTo("你好世界");

        JsonNode result = json(commit(plan.get("batchId").asText(),
                List.of(Map.of("sourceId", item.get("sourceId").asText(), "included", true, "conflict", "rename")), null));
        assertThat(result.at("/outcomes/0/status").asText()).isEqualTo("renamed");
        assertThat(result.at("/outcomes/0/id").asText()).isEqualTo("2025/hello-world-2");
        assertThat(workspace.draftsDir().resolve("2025/hello-world-2.md")).exists();
        // 原文章未被改动。
        assertThat(Files.readString(root.resolve("content/posts/2025/hello-world.md"))).contains("title: 你好世界");

        // 2) skip：同名冲突，策略 skip -> 跳过。
        JsonNode plan2 = json(analyze(md("hello-world.md", raw2)));
        JsonNode item2 = plan2.at("/items/0");
        assertThat(item2.get("conflictState").asText()).isEqualTo("exists");
        JsonNode result2 = json(commit(plan2.get("batchId").asText(),
                List.of(Map.of("sourceId", item2.get("sourceId").asText(), "included", true, "conflict", "skip")), null));
        assertThat(result2.at("/outcomes/0/status").asText()).isEqualTo("skipped");
        assertThat(result2.get("skipped").asInt()).isEqualTo(1);
        assertThat(result2.get("imported").asInt()).isZero();

        // 2b) 省略 decisions 时沿用分析阶段的默认 included：skip 冲突条目不会被偷偷导入。
        JsonNode plan2b = json(mvc.perform(multipart("/api/imports/analyze")
                        .file(md("2025-08-24-hello-world.md", raw2))
                        .param("options", "{\"conflict\":\"skip\"}")
                        .session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk()).andReturn());
        assertThat(plan2b.at("/items/0/conflictState").asText()).isEqualTo("exists");
        assertThat(plan2b.at("/items/0/included").asBoolean()).isFalse();
        JsonNode result2b = json(commit(plan2b.get("batchId").asText(), List.of(), null));
        assertThat(result2b.get("imported").asInt()).isZero();
        assertThat(result2b.get("skipped").asInt()).isEqualTo(1);
        assertThat(result2b.at("/outcomes/0/status").asText()).isEqualTo("skipped");

        // 3) overwrite：覆盖已存在草稿，旧文件备份到回收目录。
        JsonNode plan3 = json(analyze(md("overwrite-me.md", """
                ---
                title: 覆盖测试
                date: 2025-08-24 10:00:00
                ---

                第一版正文，用来创建一篇草稿。
                """)));
        String overwriteId = plan3.at("/items/0/id").asText();
        JsonNode created = json(commit(plan3.get("batchId").asText(),
                List.of(decision(plan3.at("/items/0/sourceId").asText())), null));
        assertThat(created.at("/outcomes/0/status").asText()).isEqualTo("imported");

        JsonNode plan4 = json(analyze(md("overwrite-me.md", """
                ---
                title: 覆盖测试（新版）
                date: 2025-08-24 11:00:00
                ---

                第二版正文，这次选择覆盖已有草稿。
                """)));
        JsonNode item4 = plan4.at("/items/0");
        assertThat(item4.get("conflictState").asText()).isEqualTo("exists");
        assertThat(item4.get("existingStatus").asText()).isEqualTo("DRAFT");
        JsonNode overwritten = json(commit(plan4.get("batchId").asText(),
                List.of(Map.of("sourceId", item4.get("sourceId").asText(), "included", true, "conflict", "overwrite")), null));
        assertThat(overwritten.at("/outcomes/0/status").asText()).isEqualTo("overwritten");
        assertThat(overwritten.get("overwritten").asInt()).isEqualTo(1);
        assertThat(Files.readString(workspace.draftsDir().resolve("" + overwriteId + ".md"))).contains("覆盖测试（新版）");
        // 备份存在于 data/trash 下（任意时间戳目录）。
        try (var walk = Files.walk(temp.resolve("data/trash"))) {
            assertThat(walk.anyMatch(p -> p.toString().endsWith(overwriteId + ".md"))).isTrue();
        }

        // 4) 批次内重名：两个不同文件名但同标题/同日期，第二条标为 batch_duplicate，rename 后自动加后缀。
        String dupA = """
                ---
                title: 同批重名
                date: 2026-02-02 02:02:02
                ---

                同批重名文章 A 的正文，用来验证批次内 ID 冲突与重复检测。
                """;
        String dupB = """
                ---
                title: 同批重名
                date: 2026-02-02 02:02:02
                ---

                同批重名文章 B 的正文，内容与 A 不同但标题和日期相同。
                """;
        JsonNode plan5 = json(analyze(md("same-name.md", dupA), md("same-name.md", dupB)));
        assertThat(plan5.at("/summary/total").asInt()).isEqualTo(2);
        JsonNode itemB = plan5.at("/items/1");
        assertThat(itemB.get("conflictState").asText()).isEqualTo("batch_duplicate");
        assertThat(itemB.get("duplicateReason").asText()).contains("标题");
        List<Map<String, Object>> decisions = new ArrayList<>();
        decisions.add(decision(plan5.at("/items/0/sourceId").asText()));
        decisions.add(decision(plan5.at("/items/1/sourceId").asText()));
        JsonNode result5 = json(commit(plan5.get("batchId").asText(), decisions, null));
        assertThat(result5.get("imported").asInt()).isEqualTo(2);
        assertThat(result5.at("/outcomes/0/status").asText()).isEqualTo("imported");
        assertThat(result5.at("/outcomes/1/status").asText()).isEqualTo("renamed");
        String secondId = result5.at("/outcomes/1/id").asText();
        assertThat(secondId).endsWith("-2");
        assertThat(workspace.draftsDir().resolve("" + secondId + ".md")).exists();

        // 5) 已有文章的重复内容提示（标题相同）。
        String dupExisting = """
                ---
                title: 你好世界
                date: 2025-08-24 12:00:00
                ---

                这是另一篇标题与已有文章相同的文章正文，用于验证重复提示但不阻止导入。
                """;
        JsonNode plan6 = json(analyze(md("dup-existing.md", dupExisting)));
        JsonNode item6 = plan6.at("/items/0");
        assertThat(item6.get("duplicateReason").asText()).contains("标题");
        assertThat(item6.get("duplicateOf").asText()).isEqualTo("2025/hello-world");
        assertThat(item6.get("included").asBoolean()).isTrue();
    }

    // ------------------------------------------------------------------ images / zip

    @Test
    void zipImportMatchesLocalImagesUploadsThemAndServesStagingAssets() throws Exception {
        byte[] png = TestFixtures.tinyPng();
        String md = """
                ---
                title: 带图 ZIP 文章
                date: 2026-06-01 09:00:00
                image: ./images/cover.png
                ---

                正文引用本地图片：

                ![封面](./images/cover.png)

                以及一个不存在的图片：

                ![缺失](missing.png)
                """;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            zip.putNextEntry(new ZipEntry("bundle/content/posts/2026/zip-post.md"));
            zip.write(md.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("bundle/images/cover.png"));
            zip.write(png);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("__MACOSX/._cover.png"));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }
        JsonNode plan = json(analyze(bytes("bundle.zip", "application/zip", out.toByteArray())));
        assertThat(plan.at("/summary/total").asInt()).isEqualTo(1);
        assertThat(plan.at("/warnings").toString()).doesNotContain(".__");
        JsonNode item = plan.at("/items/0");
        assertThat(item.get("id").asText()).isEqualTo("2026/zip-post");
        JsonNode images = item.get("images");
        assertThat(images.size()).isEqualTo(2);
        JsonNode local = images.get(0);
        assertThat(local.get("kind").asText()).isEqualTo("local");
        assertThat(local.get("status").asText()).isEqualTo("pending");
        assertThat(local.get("fileName").asText()).isEqualTo("cover.png");
        JsonNode missing = images.get(1);
        assertThat(missing.get("status").asText()).isEqualTo("missing");
        // previewBody 中本地图片被替换为暂存资源 URL。
        String previewBody = item.get("previewBody").asText();
        assertThat(previewBody).contains("/api/imports/staging/" + plan.get("batchId").asText() + "/asset/");
        assertThat(item.get("body").asText()).contains("./images/cover.png");

        // 暂存资源需登录；带会话可读取。
        String assetUrl = previewBody.substring(previewBody.indexOf("/api/imports/staging/"));
        assetUrl = assetUrl.substring(0, assetUrl.indexOf(')'));
        mvc.perform(get(assetUrl)).andExpect(status().isUnauthorized());
        MvcResult asset = mvc.perform(get(assetUrl).session(session)).andExpect(status().isOk()).andReturn();
        assertThat(asset.getResponse().getContentType()).startsWith("image/png");
        assertThat(asset.getResponse().getContentAsByteArray()).isEqualTo(png);

        // 暂存资源接口必须拒绝穿越到 assets 目录之外（例如批次清单）；编码的 .. 可能被容器提前拒绝（400），
        // 无论 400 还是 404，都不能返回清单内容。
        String batch = plan.get("batchId").asText();
        for (String evil : List.of("..%2F..%2Fmanifest.json", "%2e%2e%2fmanifest.json", "..%252F..%252Fmanifest.json")) {
            MvcResult blocked = mvc.perform(get("/api/imports/staging/" + batch + "/asset/" + evil).session(session)).andReturn();
            assertThat(blocked.getResponse().getStatus()).isIn(400, 404);
            assertThat(blocked.getResponse().getContentAsString()).doesNotContain("sourceId");
        }

        JsonNode result = json(commit(plan.get("batchId").asText(),
                List.of(decision(item.get("sourceId").asText())), null));
        assertThat(result.get("imported").asInt()).isEqualTo(1);
        assertThat(result.get("imagesUploaded").asInt()).isEqualTo(1);
        JsonNode outcome = result.at("/outcomes/0");
        assertThat(outcome.get("status").asText()).isEqualTo("imported");
        String savedId = outcome.get("id").asText();
        String savedText = Files.readString(workspace.draftsDir().resolve("" + savedId + ".md"), StandardCharsets.UTF_8);
        assertThat(savedText).contains("https://images.example.com/images/imports/");
        assertThat(savedText).contains("missing.png"); // 未找到的图片保留原引用
        assertThat(savedText).doesNotContain("./images/cover.png");
        assertThat(outcome.at("/images/0/status").asText()).isEqualTo("uploaded");
        assertThat(outcome.at("/images/0/url").asText()).startsWith("https://images.example.com/images/imports/");
        // 图床文件真实存在。
        try (var walk = Files.walk(root.resolve("images/imports"))) {
            assertThat(walk.anyMatch(p -> p.getFileName().toString().equals("cover.png"))).isTrue();
        }
    }

    @Test
    void localArticleUploadTransfersCoverAndBodyImagesInReferenceOrder() throws Exception {
        byte[] png = TestFixtures.tinyPng();
        String markdown = """
                ---
                title: 本地文章串行上传
                date: 2026-06-02 09:00:00
                image: cover.png
                ---

                正文第一张图：

                ![第一张](first.png)

                正文第二张图：

                ![第二张](second.png)
                """;

        // This is the local-article flow (the Markdown and its companion images are uploaded
        // separately), rather than a ZIP. The order of multipart files must not affect the
        // order in which references are transferred: cover, first.png, second.png.
        JsonNode plan = json(analyze(
                md("local-serial.md", markdown),
                bytes("second.png", "image/png", png),
                bytes("cover.png", "image/png", png),
                bytes("first.png", "image/png", png)));
        JsonNode item = plan.at("/items/0");
        assertThat(item.get("images").size()).isEqualTo(3);
        assertThat(item.at("/images/0/original").asText()).isEqualTo("cover.png");
        assertThat(item.at("/images/1/original").asText()).isEqualTo("first.png");
        assertThat(item.at("/images/2/original").asText()).isEqualTo("second.png");

        JsonNode result = json(commit(plan.get("batchId").asText(),
                List.of(decision(item.get("sourceId").asText())), null));
        assertThat(result.get("imagesUploaded").asInt()).isEqualTo(3);
        assertThat(result.at("/outcomes/0/images/0/original").asText()).isEqualTo("cover.png");
        assertThat(result.at("/outcomes/0/images/1/original").asText()).isEqualTo("first.png");
        assertThat(result.at("/outcomes/0/images/2/original").asText()).isEqualTo("second.png");
        assertThat(result.at("/outcomes/0/images/0/status").asText()).isEqualTo("uploaded");
        assertThat(result.at("/outcomes/0/images/1/status").asText()).isEqualTo("uploaded");
        assertThat(result.at("/outcomes/0/images/2/status").asText()).isEqualTo("uploaded");

        String id = result.at("/outcomes/0/id").asText();
        String saved = Files.readString(workspace.draftsDir().resolve("" + id + ".md"), StandardCharsets.UTF_8);
        assertThat(saved).contains("image: https://images.example.com/images/imports/");
        assertThat(saved).doesNotContain("image: cover.png");
        assertThat(saved).doesNotContain("(first.png)").doesNotContain("(second.png)");
    }

    @Test
    void htmlAndTextAndGbkAreConverted() throws Exception {
        String html = """
                <!doctype html><html><head><title>HTML 文章标题</title>
                <meta name="description" content="来自 HTML 的摘要"></head>
                <body><nav>导航忽略</nav><article><h1>HTML 文章标题</h1>
                <p>这是 <strong>HTML</strong> 正文，包含 <a href="https://example.com">链接</a>。</p>
                <ul><li>第一项</li><li>第二项</li></ul>
                <script>alert('x')</script></article></body></html>
                """;
        byte[] gbk = "标题：GBK 编码文章\n\n这是 GBK 编码的正文，需要正确解码才能导入。".getBytes(Charset.forName("GBK"));
        JsonNode plan = json(analyze(
                bytes("article.html", "text/html", html.getBytes(StandardCharsets.UTF_8)),
                bytes("gbk-note.txt", "text/plain", gbk)));
        assertThat(plan.at("/summary/total").asInt()).isEqualTo(2);
        JsonNode htmlItem = plan.at("/items/0");
        assertThat(htmlItem.get("format").asText()).isEqualTo("html");
        assertThat(htmlItem.get("title").asText()).isEqualTo("HTML 文章标题");
        assertThat(htmlItem.get("description").asText()).isEqualTo("来自 HTML 的摘要");
        assertThat(htmlItem.get("body").asText()).contains("**HTML**").doesNotContain("<script>").doesNotContain("导航忽略");
        assertThat(htmlItem.get("warnings").toString()).contains("HTML");

        JsonNode txtItem = plan.at("/items/1");
        assertThat(txtItem.get("format").asText()).isEqualTo("text");
        assertThat(txtItem.get("title").asText()).isEqualTo("标题：GBK 编码文章");
        assertThat(txtItem.get("body").asText()).contains("GBK 编码的正文");
        assertThat(txtItem.get("warnings").toString()).contains("GB18030");
    }

    // ------------------------------------------------------------------ options / validation

    @Test
    void libraryTargetAndSourceDraftAndInvalidDecisionValidation() throws Exception {
        String md = """
                ---
                title: 直接进文章库
                date: 2026-07-07 07:07:07
                ---

                这篇文章会被直接写入文章库，但仍需在发布中心正式发布。
                """;
        JsonNode plan = json(analyze(md("to-library.md", md)));
        // 默认 draft；commit 时把该条 target 改为 library。
        assertThat(plan.at("/items/0/target").asText()).isEqualTo("draft");
        String sourceId = plan.at("/items/0/sourceId").asText();
        JsonNode result = json(commit(plan.get("batchId").asText(),
                List.of(Map.of("sourceId", sourceId, "included", true, "target", "library")), null));
        assertThat(result.at("/outcomes/0/status").asText()).isEqualTo("imported");
        assertThat(result.at("/outcomes/0/target").asText()).isEqualTo("library");
        String id = result.at("/outcomes/0/id").asText();
        assertThat(root.resolve("content/posts/" + id + ".md")).exists();
        assertThat(result.at("/outcomes/0/publicUrl").asText()).startsWith("https://blog.example.com/");
        assertThat(result.at("/outcomes/0/editUrl").asText()).startsWith("/admin/articles/edit?key=");

        // 源文件 draft: true，即使请求 library 也只能进草稿箱。
        JsonNode plan2 = json(analyze(md("source-draft.md", """
                ---
                title: 源文件是草稿
                draft: true
                date: 2026-07-07 07:07:07
                ---

                即使选择文章库，也应进入草稿箱。
                """)));
        assertThat(plan2.at("/items/0/sourceDraft").asBoolean()).isTrue();
        assertThat(plan2.at("/items/0/target").asText()).isEqualTo("draft");
        assertThat(plan2.at("/items/0/warnings").toString()).contains("草稿");

        // 校验：空标题、非法 ID 的条目失败但不影响同批其他条目。
        String a = """
                ---
                title: 有效条目
                date: 2026-07-08 08:08:08
                ---

                这是同批中有效的那一条，验证单条失败不影响其他条目。
                """;
        String b = """
                ---
                title: 待改坏条目
                date: 2026-07-08 08:08:08
                ---

                这是会被改坏路径的那一条。
                """;
        JsonNode plan3 = json(analyze(md("valid.md", a), md("invalid.md", b)));
        String idA = plan3.at("/items/0/sourceId").asText();
        String idB = plan3.at("/items/1/sourceId").asText();
        JsonNode result3 = json(commit(plan3.get("batchId").asText(), List.of(
                Map.of("sourceId", idA, "included", true),
                Map.of("sourceId", idB, "included", true, "id", "../evil", "title", "")
        ), null));
        assertThat(result3.get("failed").asInt()).isEqualTo(1);
        assertThat(result3.get("imported").asInt()).isEqualTo(1);
        assertThat(result3.at("/outcomes/1/status").asText()).isEqualTo("failed");
        assertThat(result3.at("/outcomes/1/message").asText()).contains("标题");
        assertThat(root.resolve("content/posts/evil.md")).doesNotExist();

        // included=false 的条目被跳过。
        JsonNode plan4 = json(analyze(md("skip-me.md", """
                ---
                title: 未勾选条目
                date: 2026-07-09 09:09:09
                ---

                这条不应被导入。
                """)));
        JsonNode result4 = json(commit(plan4.get("batchId").asText(),
                List.of(Map.of("sourceId", plan4.at("/items/0/sourceId").asText(), "included", false)), null));
        assertThat(result4.get("skipped").asInt()).isEqualTo(1);
        assertThat(result4.get("imported").asInt()).isZero();
        assertThat(result4.at("/outcomes/0/status").asText()).isEqualTo("skipped");
    }

    @Test
    void importEndpointsRequireLoginAndCsrf() throws Exception {
        mvc.perform(get("/api/imports/history")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/imports/staging/imp-20260101-abcdef/asset/a.png")).andExpect(status().isUnauthorized());
        // 未登录 multipart POST 被 CSRF 过滤器拦截（403）。
        mvc.perform(multipart("/api/imports/analyze").file(md("a.md", "# A\n\nbody"))).andExpect(status().isForbidden());
        // 已登录但缺少 CSRF 头也返回 403。
        mvc.perform(multipart("/api/imports/analyze").file(md("a.md", "# A\n\nbody")).session(session))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/imports/commit").session(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"batchId\":\"imp-20260101-abcdef\",\"items\":[]}"))
                .andExpect(status().isForbidden());
    }

    // ------------------------------------------------------------------ review regressions

    @Test
    void overwriteNeverDeletesTheOtherSideAndReferencesSurvive() throws Exception {
        // 1) 文章库已有 2025/hello-world；以草稿为目标选择 overwrite 时，绝不能删掉已发布文章。
        String raw = """
                ---
                title: 你好世界
                date: 2025-08-24 10:00:00
                ---

                这条内容想以草稿身份覆盖同 ID 内容，但文章库中的已发布文章必须保留。
                """;
        // 用文章库中已有 ID 作为目标：把 folderPrefix 设为 2025 且文件名对应 hello-world。
        JsonNode plan = json(mvc.perform(multipart("/api/imports/analyze")
                        .file(md("hello-world.md", raw))
                        .param("options", "{\"target\":\"draft\",\"conflict\":\"overwrite\"}")
                        .session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk()).andReturn());
        JsonNode item = plan.at("/items/0");
        assertThat(item.get("id").asText()).isEqualTo("2025/hello-world");
        assertThat(item.get("existingStatus").asText()).isEqualTo("PUBLISHED");
        JsonNode result = json(commit(plan.get("batchId").asText(),
                List.of(Map.of("sourceId", item.get("sourceId").asText(), "included", true,
                        "target", "draft", "conflict", "overwrite")), null));
        // 另一侧已存在 → 不能安全覆盖，自动改名而不是删掉已发布文章。
        assertThat(result.at("/outcomes/0/status").asText()).isEqualTo("renamed");
        String newId = result.at("/outcomes/0/id").asText();
        assertThat(newId).isNotEqualTo("2025/hello-world");
        assertThat(root.resolve("content/posts/2025/hello-world.md")).exists();
        assertThat(Files.readString(root.resolve("content/posts/2025/hello-world.md"))).contains("title: 你好世界");
        assertThat(workspace.draftsDir().resolve("" + newId + ".md")).exists();
        assertThat(temp.resolve("data/trash/imports/content/posts/2025/hello-world.md")).doesNotExist();

        // 2) references 是博客合法字段：经导入后必须原样保留，不能被静默丢弃。
        JsonNode plan2 = json(analyze(md("with-references.md", """
                ---
                title: 带参考链接的文章
                date: 2026-10-10 10:10:10
                references:
                  - title: 参考资料甲
                    link: https://example.com/a
                  - title: 参考资料乙
                    link: https://example.com/b
                ---

                正文里引用了两份资料，导入后 front matter 的 references 应完整保留。
                """)));
        String sourceId = plan2.at("/items/0/sourceId").asText();
        JsonNode result2 = json(commit(plan2.get("batchId").asText(),
                List.of(Map.of("sourceId", sourceId, "included", true)), null));
        assertThat(result2.at("/outcomes/0/status").asText()).isEqualTo("imported");
        String saved = Files.readString(workspace.draftsDir().resolve("" + result2.at("/outcomes/0/id").asText() + ".md"));
        assertThat(saved).contains("references:").contains("参考资料甲").contains("https://example.com/a");
    }

    @Test
    void longDescriptionIsTruncatedAtAnalyzeAndSourceDraftCannotBeForcedIntoLibrary() throws Exception {
        String longDesc = "摘".repeat(350);
        JsonNode plan = json(analyze(md("long-desc.md", "---\ntitle: 长摘要测试\ndate: 2026-11-11 11:11:11\ndescription: " + longDesc + "\n---\n\n正文。")));
        JsonNode item = plan.at("/items/0");
        assertThat(item.get("description").asText().length()).isEqualTo(300);
        assertThat(item.get("errors").size()).isZero();
        assertThat(item.get("warnings").toString()).contains("截断");
        JsonNode result = json(commit(plan.get("batchId").asText(),
                List.of(Map.of("sourceId", item.get("sourceId").asText(), "included", true)), null));
        assertThat(result.at("/outcomes/0/status").asText()).isEqualTo("imported");

        // 源文件 draft:true 时，显式请求文章库应得到明确错误，而不是静默降级。
        JsonNode plan2 = json(mvc.perform(multipart("/api/imports/analyze")
                        .file(md("src-draft.md", """
                                ---
                                title: 源草稿
                                draft: true
                                date: 2026-11-12 11:11:11
                                ---

                                这是源文件标记为草稿的文章。
                                """))
                        .param("options", "{\"target\":\"draft\"}")
                        .session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk()).andReturn());
        JsonNode item2 = plan2.at("/items/0");
        assertThat(item2.get("target").asText()).isEqualTo("draft");
        assertThat(item2.get("sourceDraft").asBoolean()).isTrue();
        // 前端会保留该条目在草稿箱；若仍显式请求 library，则必须明确失败而不是静默降级。
        JsonNode result2 = json(commit(plan2.get("batchId").asText(),
                List.of(Map.of("sourceId", item2.get("sourceId").asText(), "included", true, "target", "library")), null));
        assertThat(result2.at("/outcomes/0/status").asText()).isEqualTo("failed");
        assertThat(result2.at("/outcomes/0/message").asText()).contains("draft: true");
        assertThat(root.resolve("content/posts/2026/src-draft.md")).doesNotExist();
        assertThat(workspace.draftsDir().resolve("2026/src-draft.md")).doesNotExist();

        // 用户按默认（草稿箱）提交时，sourceDraft 条目照常写入草稿箱。
        JsonNode plan3 = json(analyze(md("src-draft.md", "---\ntitle: 源草稿\ndraft: true\ndate: 2026-11-12 11:11:11\n---\n\n正文。")));
        JsonNode result3 = json(commit(plan3.get("batchId").asText(),
                List.of(Map.of("sourceId", plan3.at("/items/0/sourceId").asText(), "included", true)), null));
        assertThat(result3.at("/outcomes/0/status").asText()).isEqualTo("imported");
        assertThat(result3.at("/outcomes/0/target").asText()).isEqualTo("draft");
        assertThat(workspace.draftsDir().resolve("2026/src-draft.md")).exists();
        assertThat(root.resolve("content/posts/2026/src-draft.md")).doesNotExist();
    }

    @Test
    void veryLongIdConflictDoesNotLoopAndIsTruncatedWithinLimit() throws Exception {
        String longLeaf = "a".repeat(160);
        String raw = "---\ntitle: 超长路径测试\ndate: 2026-12-01 01:02:03\n---\n\n正文内容，测试非常长的路径发生冲突时自动改名不会卡死。";
        JsonNode plan = json(analyze(md(longLeaf + ".md", raw)));
        String firstId = plan.at("/items/0/id").asText();
        assertThat(firstId.length()).isLessThanOrEqualTo(200);
        // 先导入一次，让该 ID 被占用。
        JsonNode r1 = json(commit(plan.get("batchId").asText(),
                List.of(Map.of("sourceId", plan.at("/items/0/sourceId").asText(), "included", true)), null));
        assertThat(r1.at("/outcomes/0/status").asText()).isEqualTo("imported");

        // 再次导入同一 ID + rename：必须很快返回且结果仍是合法 ID。
        JsonNode plan2 = json(analyze(md(longLeaf + ".md", raw)));
        JsonNode r2 = json(commit(plan2.get("batchId").asText(),
                List.of(Map.of("sourceId", plan2.at("/items/0/sourceId").asText(), "included", true, "conflict", "rename")), null));
        String secondId = r2.at("/outcomes/0/id").asText();
        assertThat(r2.at("/outcomes/0/status").asText()).isEqualTo("renamed");
        assertThat(secondId.length()).isLessThanOrEqualTo(200);
        assertThat(secondId).isNotEqualTo(firstId);
    }

    // ------------------------------------------------------------------ misc

    @Test
    void analyzedPlanReflectsOptionsAndDuplicateContentDetection() throws Exception {
        String body = "这是一段足够长的正文，用来验证正文内容哈希的重复检测逻辑是否生效。它至少需要超过四十个字符，以便被纳入重复内容索引。";
        String first = "---\ntitle: 重复内容 A\ndate: 2026-09-01 10:00:00\n---\n\n" + body;
        String second = "---\ntitle: 重复内容 B\ndate: 2026-09-02 10:00:00\n---\n\n" + body;
        // 先导入 A。
        JsonNode plan1 = json(analyze(md("repeat-a.md", first)));
        String result1 = commit(plan1.get("batchId").asText(), List.of(decision(plan1.at("/items/0/sourceId").asText())), null)
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(mapper.readTree(result1).get("imported").asInt()).isEqualTo(1);

        // 再分析 B：应提示正文与已有文章相同。
        JsonNode plan2 = json(analyze(md("repeat-b.md", second)));
        JsonNode item = plan2.at("/items/0");
        assertThat(item.get("duplicateReason").asText()).contains("正文");
        assertThat(item.get("duplicateOf").asText()).isEqualTo("2026/repeat-a");

        // 选项：统一前缀、强制草稿、stripTitleHeading=false 保留 H1。
        String raw = "---\ntitle: 前缀测试\ndate: 2026-09-03 10:00:00\n---\n\n# 前缀测试\n\n正文。";
        MvcResult prefixed = mvc.perform(multipart("/api/imports/analyze")
                .file(md("index.md", raw))
                .param("options", "{\"folderPrefix\":\"imports/2026\",\"stripTitleHeading\":false,\"extractDescription\":false}")
                .session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk()).andReturn();
        JsonNode prefItem = json(prefixed).at("/items/0");
        assertThat(prefItem.get("id").asText()).isEqualTo("imports/2026/前缀测试");
        assertThat(prefItem.get("body").asText()).contains("# 前缀测试");
        assertThat(prefItem.get("description").asText()).isEmpty();
    }
}
