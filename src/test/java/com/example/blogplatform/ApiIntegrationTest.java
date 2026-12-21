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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ApiIntegrationTest {

    @TempDir
    static Path temp;
    static Path root;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        root = TestFixtures.createWorkspace(temp);
        TestFixtures.configure(registry, root, temp);
    }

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
        // Clean up any uploaded test files left from earlier test runs.
        Files.deleteIfExists(root.resolve("images/uploads/test/upload.png"));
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
        JsonNode node = mapper.readTree(after.getResponse().getContentAsString());
        assertThat(node.get("authenticated").asBoolean()).isTrue();
        csrf = node.get("csrfToken").asText();
    }

    // ------------------------------------------------------------------ auth

    @Test
    void healthAndLoginPageArePublicButApiRequiresLogin() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/api/articles")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get("/api/dashboard")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/publish/state")).andExpect(status().isUnauthorized());
        assertThat(Files.isDirectory(Path.of("src/main/resources/static/admin"))).isTrue();
    }

    @Test
    void wrongPasswordIsRejectedWithFriendlyError() throws Exception {
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong-password\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void writeRequestsWithoutCsrfAreForbidden() throws Exception {
        mvc.perform(put("/api/drafts/2026/csrf-test").session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(articleJson("标题", "正文")))
                .andExpect(status().isForbidden());
        assertThat(Files.exists(temp.resolve("data/drafts/2026/csrf-test.md"))).isFalse();
    }

    @Test
    void dashboardAndHealthcheckReturnAgreeingCounts() throws Exception {
        JsonNode dash = json(mvc.perform(get("/api/dashboard").session(session))
                .andExpect(status().isOk()).andReturn());
        assertThat(dash.at("/counts/published").asInt()).isEqualTo(2);
        assertThat(dash.at("/counts/images").asInt()).isEqualTo(3);
        assertThat(dash.at("/workspace/branch").asText()).isEqualTo("main");
        assertThat(dash.at("/pending/total").asInt()).isZero();

        JsonNode health = json(mvc.perform(get("/api/healthcheck").session(session))
                .andExpect(status().isOk()).andReturn());
        assertThat(health.at("/stats/articles").asInt()).isEqualTo(2);
        assertThat(health.at("/stats/missingReferences").asInt()).isZero();
        assertThat(health.at("/stats/unusedImages").asInt()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ article HTTP flows

    @Test
    void fullArticleDraftFlowOverHttp() throws Exception {
        String body = articleJson("HTTP 标题", "## 正文\n\n内容");
        mvc.perform(put("/api/drafts/2026/http-flow").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.id").value("2026/http-flow"));

        mvc.perform(get("/api/drafts/2026/http-flow").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("HTTP 标题"))
                .andExpect(jsonPath("$.body").value("## 正文\n\n内容"));
        mvc.perform(get("/api/drafts").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));

        mvc.perform(post("/api/drafts/2026/http-flow/publish").session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.article.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.article.publicUrl").value("https://blog.example.com/2026/http-flow"));
        mvc.perform(get("/api/drafts").session(session)).andExpect(jsonPath("$.total").value(0));

        mvc.perform(get("/api/publish/state").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending.articles").value(1))
                .andExpect(jsonPath("$.pending.changes[0].path").value("content/posts/2026/http-flow.md"));

        mvc.perform(post("/api/articles/2026/http-flow/unpublish").session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draft.status").value("DRAFT"));
        mvc.perform(get("/api/drafts/2026/http-flow").session(session)).andExpect(status().isOk());
    }

    @Test
    void articlePathsWithSpacesAndChineseWorkOverHttp() throws Exception {
        mvc.perform(get(java.net.URI.create("/api/articles/2025/Sring%20Ai")).session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("2025/Sring Ai"))
                .andExpect(jsonPath("$.urlPath").value("/2025/sring-ai"));
        mvc.perform(put(java.net.URI.create("/api/articles/2025/Sring%20Ai")).session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(articleJson("Spring AI 新标题", "更新后的正文")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Spring AI 新标题"))
                .andExpect(jsonPath("$.body").value("更新后的正文"));
        assertThat(Files.readString(root.resolve("content/posts/2025/Sring Ai.md"))).contains("Spring AI 新标题");
    }

    @Test
    void invalidArticlePayloadsReturnStructuredErrors() throws Exception {
        // title blank -> validation error with field details
        mvc.perform(put("/api/drafts/2026/bad").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(articleJson("", "body")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details.title").exists());
        // malformed JSON
        mvc.perform(put("/api/drafts/2026/bad").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        // traversal id -> 400
        mvc.perform(get("/api/articles/..%2F..%2Fetc%2Fpasswd").session(session))
                .andExpect(status().is4xxClientError());
        // missing article -> 404 structured
        mvc.perform(get("/api/articles/2099/none").session(session))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ARTICLE_NOT_FOUND"));
        mvc.perform(put("/api/articles/2099/none").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(articleJson("x", "y")))
                .andExpect(status().isNotFound());
    }

    @Test
    void previewEndpointSanitizesAndCounts() throws Exception {
        JsonNode result = json(mvc.perform(post("/api/preview").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"## 标题\\n\\n<script>alert(1)</script>\\n\\n**粗体**\"}"))
                .andExpect(status().isOk()).andReturn());
        assertThat(result.get("html").asText()).contains("<h2>标题</h2>").contains("<strong>粗体</strong>")
                .doesNotContain("<script>");
        assertThat(result.get("wordCount").asInt()).isGreaterThan(0);
    }

    // ------------------------------------------------------------------ images

    @Test
    void imageUploadListReferenceAndDeleteFlow() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "img.png", "image/png", TestFixtures.tinyPng());
        MvcResult upload = mvc.perform(multipart("/api/images").file(file).param("folder", "uploads/test")
                        .session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.item.path").value("uploads/test/img.png"))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andReturn();
        String path = mapper.readTree(upload.getResponse().getContentAsString()).at("/item/path").asText();
        assertThat(Files.exists(root.resolve("images/" + path))).isTrue();

        // duplicate upload reuses the existing file
        mvc.perform(multipart("/api/images").file(file).param("folder", "uploads/test")
                        .session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.duplicate").value(true));

        // preview raw
        mvc.perform(get("/api/images/raw").param("path", path).session(session))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentType()).isEqualTo("image/png"));
        // unreferenced upload can be deleted
        mvc.perform(delete("/api/images").param("path", path).session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(true));
        assertThat(Files.exists(root.resolve("images/" + path))).isFalse();
    }

    @Test
    void deletingReferencedImageNeedsForceAndReportsReferences() throws Exception {
        mvc.perform(delete("/api/images").param("path", "cover.png").session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IMAGE_IN_USE"))
                .andExpect(jsonPath("$.details.references").value(1))
                .andExpect(jsonPath("$.details.referencedBy[0]").value("content/posts/2025/hello-world.md"));
        assertThat(Files.exists(root.resolve("images/cover.png"))).isTrue();
        mvc.perform(delete("/api/images").param("path", "cover.png").param("force", "true")
                        .session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        assertThat(Files.exists(root.resolve("images/cover.png"))).isFalse();
    }

    @Test
    void renamingImageUpdatesReferencesAndRejectsConflicts() throws Exception {
        mvc.perform(patch("/api/images").param("path", "cover.png")
                        .session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"cover-renamed.png\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.renamed").value(true))
                .andExpect(jsonPath("$.oldPath").value("cover.png"))
                .andExpect(jsonPath("$.item.path").value("cover-renamed.png"))
                .andExpect(jsonPath("$.updatedReferences").value(2))
                .andExpect(jsonPath("$.updatedFiles[0]").value("content/posts/2025/hello-world.md"))
                .andExpect(jsonPath("$.synced").value(false));

        assertThat(Files.exists(root.resolve("images/cover.png"))).isFalse();
        assertThat(Files.exists(root.resolve("images/cover-renamed.png"))).isTrue();
        assertThat(Files.readString(root.resolve("content/posts/2025/hello-world.md")))
                .contains("https://images.example.com/images/cover-renamed.png")
                .doesNotContain("/images/cover.png");

        JsonNode audit = json(mvc.perform(get("/api/audit").param("size", "5").session(session))
                .andExpect(status().isOk()).andReturn());
        assertThat(audit.at("/items/0/action").asText()).isEqualTo("IMAGE_RENAME");
        assertThat(audit.at("/items/0/target").asText()).isEqualTo("cover-renamed.png");

        JsonNode list = json(mvc.perform(get("/api/images").param("q", "cover-renamed")
                        .session(session))
                .andExpect(status().isOk()).andReturn());
        assertThat(list.get("total").asInt()).isEqualTo(1);
        assertThat(list.at("/items/0/referencedBy/0").asText())
                .isEqualTo("content/posts/2025/hello-world.md");

        mvc.perform(patch("/api/images").param("path", "cover-renamed.png")
                        .session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"truly-unused.png\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IMAGE_NAME_CONFLICT"));
        assertThat(Files.exists(root.resolve("images/cover-renamed.png"))).isTrue();
        assertThat(Files.exists(root.resolve("images/truly-unused.png"))).isTrue();
    }

    @Test
    void imageRenameRequiresCsrfAndValidatesName() throws Exception {
        mvc.perform(patch("/api/images").param("path", "cover.png")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"new-cover.png\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/images").param("path", "cover.png")
                        .session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"new-cover.png\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/images").param("path", "cover.png")
                        .session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"covers/new-cover.png\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_IMAGE_NAME"));
        mvc.perform(patch("/api/images").param("path", "cover.png")
                        .session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"new-cover.jpg\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMAGE_EXTENSION_CHANGE"));
        assertThat(Files.exists(root.resolve("images/cover.png"))).isTrue();
    }

    // ------------------------------------------------------------------ publish / audit / system

    @Test
    void publishJobCanBeStartedAndStreamsUntilDone() throws Exception {
        // There must be a pending change.
        Files.writeString(root.resolve("content/posts/2025/hello-world.md"),
                Files.readString(root.resolve("content/posts/2025/hello-world.md")) + "\n补充。\n");
        MvcResult started = mvc.perform(post("/api/publish").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"PUBLISH\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.id").exists())
                .andReturn();
        long jobId = mapper.readTree(started.getResponse().getContentAsString()).at("/job/id").asLong();
        String all = "";
        long offset = 0;
        long deadline = System.currentTimeMillis() + 10_000;
        boolean done = false;
        while (!done && System.currentTimeMillis() < deadline) {
            JsonNode chunk = json(mvc.perform(get("/api/publish/jobs/" + jobId + "/log")
                    .param("offset", String.valueOf(offset)).session(session)).andReturn());
            all += chunk.get("content").asText();
            offset = chunk.get("nextOffset").asLong();
            done = chunk.get("done").asBoolean();
            if (!done) {
                Thread.sleep(50);
            }
        }
        assertThat(done).isTrue();
        assertThat(all).contains("publish start").contains("发布完成");
        mvc.perform(get("/api/publish/jobs/" + jobId).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCESS"));
        mvc.perform(get("/api/publish/jobs").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    }

    @Test
    void fastPublishCanBeStartedForContentChanges() throws Exception {
        Files.writeString(root.resolve("content/posts/2025/hello-world.md"),
                Files.readString(root.resolve("content/posts/2025/hello-world.md")) + "\n快速发布补充。\n");
        MvcResult started = mvc.perform(post("/api/publish").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"FAST_PUBLISH\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.type").value("FAST_PUBLISH"))
                .andReturn();
        long jobId = mapper.readTree(started.getResponse().getContentAsString()).at("/job/id").asLong();
        String all = "";
        long offset = 0;
        long deadline = System.currentTimeMillis() + 10_000;
        boolean done = false;
        while (!done && System.currentTimeMillis() < deadline) {
            JsonNode chunk = json(mvc.perform(get("/api/publish/jobs/" + jobId + "/log")
                    .param("offset", String.valueOf(offset)).session(session)).andReturn());
            all += chunk.get("content").asText();
            offset = chunk.get("nextOffset").asLong();
            done = chunk.get("done").asBoolean();
            if (!done) {
                Thread.sleep(50);
            }
        }
        assertThat(done).isTrue();
        assertThat(all).contains("fast publish start").contains("快速发布完成");
        mvc.perform(get("/api/publish/jobs/" + jobId).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCESS"));
    }

    @Test
    void fastPublishRejectsCodeChangesWithoutStartingAJob() throws Exception {
        Files.writeString(root.resolve("blog.config.ts"), "// changed\n", StandardCharsets.UTF_8);
        mvc.perform(post("/api/publish").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"FAST_PUBLISH\",\"includeOtherChanges\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FAST_PUBLISH_REQUIRES_FULL"));
    }

    @Test
    void publishWithoutPendingChangesIsRejected() throws Exception {
        mvc.perform(post("/api/publish").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NOTHING_TO_PUBLISH"));
    }

    @Test
    void auditAndSystemInfoExposeOperationalDetails() throws Exception {
        JsonNode info = json(mvc.perform(get("/api/system/info").session(session)).andExpect(status().isOk()).andReturn());
        assertThat(info.at("/workspace/root").asText()).isEqualTo(root.toString());
        assertThat(info.at("/runtime/javaVersion").asText()).isNotBlank();
        assertThat(info.at("/docs/swagger").asText()).isEqualTo("/swagger-ui.html");
        assertThat(info.at("/admin/passwordSource").asText()).isEqualTo("environment");

        JsonNode audit = json(mvc.perform(get("/api/audit").session(session)).andExpect(status().isOk()).andReturn());
        assertThat(audit.get("total").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(audit.at("/items/0/action").asText()).isEqualTo("LOGIN");
    }

    @Test
    void adminSpaAndDeepLinksAreServed() throws Exception {
        mvc.perform(get("/admin/")).andExpect(status().isOk());
        mvc.perform(get("/admin/articles")).andExpect(status().isOk());
        mvc.perform(get("/admin/images")).andExpect(status().isOk());
        mvc.perform(get("/admin/publish")).andExpect(status().isOk());
        mvc.perform(get("/admin/not-a-real-asset.js")).andExpect(status().isNotFound());
        mvc.perform(get("/")).andExpect(status().is3xxRedirection());
    }

    // ------------------------------------------------------------------ 说说 (moments) HTTP flow

    @Test
    void momentsCrudFlowOverHttpAndPendingClassification() throws Exception {
        mvc.perform(get("/api/moments").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.all").value(2))
                .andExpect(jsonPath("$.items[0].id").value("2025-08-30-1730"))
                .andExpect(jsonPath("$.items[0].needsPublish").value(false));

        mvc.perform(get("/api/moments").param("q", "咖啡").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].title").value("咖啡时光"));

        mvc.perform(get("/api/moments").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.tags").isArray());

        String payload = mapper.writeValueAsString(Map.of(
                "content", "今天傍晚的云特别好看。",
                "title", "傍晚的云",
                "date", "2026-12-20 18:30:00",
                "mood", "平静",
                "weather", "晴天",
                "location", "郑州",
                "tags", java.util.List.of("日常"),
                "image", "https://images.example.com/images/cover.png"
        ));
        MvcResult created = mvc.perform(post("/api/moments").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("2026-12-20-1830"))
                .andExpect(jsonPath("$.title").value("傍晚的云"))
                .andExpect(jsonPath("$.needsPublish").value(true))
                .andReturn();
        String id = json(created).get("id").asText();
        assertThat(Files.readString(root.resolve("content/novel/" + id + ".md"))).contains("content: 今天傍晚的云特别好看。");

        // Pending state reports the new moment separately from articles/images/other.
        mvc.perform(get("/api/publish/state").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending.moments").value(1))
                .andExpect(jsonPath("$.pending.articles").value(0))
                .andExpect(jsonPath("$.pending.other").value(0))
                .andExpect(jsonPath("$.pending.total").value(1))
                .andExpect(jsonPath("$.pending.changes[0].path").value("content/novel/" + id + ".md"))
                .andExpect(jsonPath("$.pending.changes[0].kind").value("moment"));
        mvc.perform(get("/api/dashboard").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.moments").value(3))
                .andExpect(jsonPath("$.pending.moments").value(1))
                .andExpect(jsonPath("$.recentMoments[0].id").value(id));

        // Update keeps the id and existing fields not present in a partial payload.
        String update = mapper.writeValueAsString(Map.of("content", "改写成另一段。", "mood", "开心"));
        mvc.perform(put("/api/moments/" + id).session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(update))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").value("改写成另一段。"))
                .andExpect(jsonPath("$.mood").value("开心"))
                .andExpect(jsonPath("$.location").value("郑州"));

        // Validation and path safety.
        mvc.perform(post("/api/moments").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/moments/..%2F..%2Fsecret").session(session))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/moments/nope").session(session))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("MOMENT_NOT_FOUND"));

        // Health report counts moments and flags nothing for a valid moment.
        JsonNode health = json(mvc.perform(get("/api/healthcheck").session(session)).andExpect(status().isOk()).andReturn());
        assertThat(health.at("/stats/moments").asInt()).isEqualTo(3);

        mvc.perform(delete("/api/moments/" + id).session(session).header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        assertThat(root.resolve("content/novel/" + id + ".md")).doesNotExist();
        mvc.perform(get("/api/moments/" + id).session(session)).andExpect(status().isNotFound());
        mvc.perform(get("/api/publish/state").session(session)).andExpect(jsonPath("$.pending.moments").value(0));
    }

    @Test
    void momentsRequireLoginAndCsrf() throws Exception {
        mvc.perform(get("/api/moments")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/moments/2025-08-30-1730")).andExpect(status().isUnauthorized());
        // 未登录写请求会被 CSRF 过滤器先拦截（403）；已登录但缺 CSRF 同样 403。
        mvc.perform(post("/api/moments").contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/moments").session(session).contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/moments/咖啡时光").session(session)).andExpect(status().isForbidden());
    }

    @Test
    void momentReferencesAreLinkedAndDoNotBreakImageReferences() throws Exception {
        // A moment referencing an image should show up in image reference details.
        String payload = mapper.writeValueAsString(Map.of(
                "content", "配图说说", "date", "2026-12-20 19:00:00",
                "image", "https://images.example.com/images/cover.png"));
        MvcResult created = mvc.perform(post("/api/moments").session(session).header("X-XSRF-TOKEN", csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isCreated()).andReturn();
        String id = json(created).get("id").asText();
        JsonNode list = json(mvc.perform(get("/api/images").session(session)).andReturn());
        JsonNode cover = null;
        for (JsonNode item : list.get("items")) {
            if (item.get("path").asText().equals("cover.png")) cover = item;
        }
        assertThat(cover).isNotNull();
        assertThat(cover.get("referencedBy").toString()).contains("content/novel/" + id + ".md");
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String articleJson(String title, String body) throws Exception {
        return mapper.writeValueAsString(Map.of(
                "title", title,
                "description", "测试摘要",
                "date", "2026-12-19 22:00:00",
                "type", "tech",
                "categories", java.util.List.of("代码"),
                "tags", java.util.List.of("Java"),
                "recommend", 1,
                "body", body
        ));
    }
}
