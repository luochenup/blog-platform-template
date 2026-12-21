package com.example.blogplatform;

import com.example.blogplatform.config.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.*;
import java.nio.file.*;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class OnboardingIntegrationTest {
    @TempDir static Path temp;
    @DynamicPropertySource static void props(DynamicPropertyRegistry registry) {
        registry.add("platform.workspace-root", () -> "");
        registry.add("platform.data-dir", () -> temp.toString());
        registry.add("platform.database-url", () -> "jdbc:h2:mem:onboarding;DB_CLOSE_DELAY=-1");
        registry.add("platform.admin.password", () -> "");
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired WorkspaceService workspace;
    @Test void firstLoginMustChangePasswordBeforeConfiguringAndConfigurationSurvivesReload() throws Exception {
        mvc.perform(get("/api/instance")).andExpect(status().isUnauthorized());
        var session=login("BlogAdmin123!");
        JsonNode me=read(mvc.perform(get("/api/auth/me").session(session)).andReturn());
        assertThat(me.path("passwordChangeRequired").asBoolean()).isTrue();
        assertThat(me.path("setupRequired").asBoolean()).isTrue();
        String csrf=me.path("csrfToken").asText();
        mvc.perform(get("/api/articles").session(session)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"));
        mvc.perform(get("/api/instance").session(session)).andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/password").session(session).header("X-XSRF-TOKEN",csrf).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("currentPassword","BlogAdmin123!","newPassword","BlogAdmin123!")))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/password").session(session).header("X-XSRF-TOKEN",csrf).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("currentPassword","BlogAdmin123!","newPassword","My-New-Password-2026!")))).andExpect(status().isOk());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"admin\",\"password\":\"BlogAdmin123!\"}")).andExpect(status().isUnauthorized());
        session=login("My-New-Password-2026!");
        me=read(mvc.perform(get("/api/auth/me").session(session)).andReturn());
        assertThat(me.path("passwordChangeRequired").asBoolean()).isFalse(); csrf=me.path("csrfToken").asText();
        mvc.perform(get("/api/articles").session(session)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SETUP_REQUIRED"));
        mvc.perform(post("/api/instance/demo").session(session)).andExpect(status().isForbidden());
        JsonNode demo=read(mvc.perform(post("/api/instance/demo").session(session).header("X-XSRF-TOKEN",csrf)).andExpect(status().isOk()).andReturn());
        var settings=read(mvc.perform(get("/api/instance").session(session)).andReturn()).path("settings").deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) settings).put("workspaceRoot", demo.path("workspaceRoot").asText());
        mvc.perform(put("/api/instance").session(session).header("X-XSRF-TOKEN",csrf).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(settings))).andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(true));
        mvc.perform(post("/api/instance/images/clone").session(session).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/instance/images/clone").session(session).header("X-XSRF-TOKEN",csrf).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("repository","https://github.com/example/images","branch","main")))).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMAGES_NOT_EMPTY"));
        assertThat(Files.exists(workspace.imagesDir().resolve("forest.png"))).isTrue();
        PlatformProperties reloaded=new PlatformProperties(); LocalSettingsStore.load(reloaded,temp);
        assertThat(reloaded.getWorkspaceRoot()).isEqualTo(workspace.root().toString());
        ((com.fasterxml.jackson.databind.node.ObjectNode) settings).put("siteUrl","javascript:alert(1)");
        mvc.perform(put("/api/instance").session(session).header("X-XSRF-TOKEN",csrf).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(settings))).andExpect(status().isBadRequest());
        assertThat(workspace.properties().getSiteUrl()).isEqualTo("https://blog.example.com");
        assertThat(Files.readString(temp.resolve("instance.json"))).doesNotContain("My-New-Password").doesNotContain("BlogAdmin123!");
        mvc.perform(get("/api/articles").session(session)).andExpect(status().isOk());
    }
    MockHttpSession login(String password) throws Exception {
        MvcResult result=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("username","admin","password",password)))).andExpect(status().isOk()).andReturn();
        return (MockHttpSession)result.getRequest().getSession(false);
    }
    JsonNode read(MvcResult result) throws Exception { return json.readTree(result.getResponse().getContentAsString()); }
}
