package com.example.blogplatform.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The standalone platform resolves the blog workspace and keeps its data outside it. */
class WorkspaceServiceTest {

    @TempDir
    Path temp;

    private static void createBlog(Path dir) throws Exception {
        Files.createDirectories(dir.resolve("content/posts"));
        Files.createDirectories(dir.resolve("images"));
    }

    private WorkspaceService withPlatformHome(Path platformHome, PlatformProperties props) {
        String previous = System.getProperty("platform.home");
        System.setProperty("platform.home", platformHome.toString());
        try {
            return new WorkspaceService(props);
        } finally {
            if (previous == null) {
                System.clearProperty("platform.home");
            } else {
                System.setProperty("platform.home", previous);
            }
        }
    }

    @Test
    void resolvesExplicitBlogWorkspaceAndKeepsDataInsidePlatformProject() throws Exception {
        Path platform = temp.resolve("blog-platform");
        Files.createDirectories(platform);
        Path blog = temp.resolve("blog");
        createBlog(blog);

        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(blog.toString());
        WorkspaceService workspace = withPlatformHome(platform, props);
        workspace.prepare();

        assertThat(workspace.platformHome()).isEqualTo(platform);
        assertThat(workspace.root()).isEqualTo(blog);
        assertThat(workspace.dataDir()).isEqualTo(platform.resolve("data"));
        assertThat(workspace.draftsDir()).startsWith(platform.resolve("data/blogs"));
        assertThat(workspace.imagesDir()).isEqualTo(blog.resolve("images"));
        assertThat(Files.isDirectory(workspace.draftsDir())).isTrue();
        // The blog repository must not receive platform runtime folders.
        assertThat(Files.exists(blog.resolve(".blog-platform"))).isFalse();
        assertThat(Files.exists(blog.resolve("data"))).isFalse();
    }

    @Test
    void workspacePathFileSelectsExplicitRootAndResolvesRelativePaths() throws Exception {
        Path platform = temp.resolve("platform");
        Files.createDirectories(platform);

        Path custom = temp.resolve("custom-blog");
        createBlog(custom);
        Files.writeString(platform.resolve("workspace-path.txt"), "../custom-blog\n", StandardCharsets.UTF_8);

        PlatformProperties props = new PlatformProperties();
        WorkspaceService workspace = withPlatformHome(platform, props);
        assertThat(workspace.root()).isEqualTo(custom);
        assertThat(workspace.dataDir()).isEqualTo(platform.resolve("data"));
    }

    @Test
    void explicitRelativeWorkspaceRootIsResolvedAgainstPlatformHome() throws Exception {
        Path platform = temp.resolve("blog-platform");
        Files.createDirectories(platform);
        createBlog(temp.resolve("my-blog"));

        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot("../my-blog");
        props.setDataDir("runtime");
        WorkspaceService workspace = withPlatformHome(platform, props);
        assertThat(workspace.root()).isEqualTo(temp.resolve("my-blog"));
        assertThat(workspace.dataDir()).isEqualTo(platform.resolve("runtime"));
    }

    @Test
    void startsWithoutWorkspaceForBrowserSetup() throws Exception {
        Path platform = temp.resolve("blog-platform");
        Files.createDirectories(platform);
        PlatformProperties props = new PlatformProperties();
        WorkspaceService workspace = withPlatformHome(platform, props);
        workspace.prepare();
        assertThat(workspace.isConfigured()).isFalse();
        assertThat(Files.isDirectory(workspace.dataDir())).isTrue();
    }
    @Test
    void switchingBlogsSeparatesDraftStorageAndRestoresTheOriginalDrafts() throws Exception {
        Path platform=temp.resolve("platform"), first=temp.resolve("first"), second=temp.resolve("second");
        Files.createDirectories(platform); createBlog(first); createBlog(second);
        PlatformProperties props=new PlatformProperties(); props.setWorkspaceRoot(first.toString());
        WorkspaceService workspace=withPlatformHome(platform,props); workspace.prepare();
        Path drafts=workspace.draftsDir(); Files.writeString(drafts.resolve("private.md"),"first blog draft");
        workspace.useWorkspace(second);
        assertThat(workspace.draftsDir()).isNotEqualTo(drafts);
        assertThat(Files.exists(workspace.draftsDir().resolve("private.md"))).isFalse();
        workspace.useWorkspace(first);
        assertThat(Files.readString(workspace.draftsDir().resolve("private.md"))).isEqualTo("first blog draft");
    }

    @Test
    void invalidSavedWorkspaceCanBeRepairedThroughTheBrowser() throws Exception {
        Path platform=temp.resolve("platform"); Files.createDirectories(platform);
        PlatformProperties props=new PlatformProperties(); props.setWorkspaceRoot(temp.resolve("removed").toString());
        WorkspaceService workspace=withPlatformHome(platform,props); workspace.prepare();
        assertThat(workspace.isConfigured()).isFalse();
    }

}
