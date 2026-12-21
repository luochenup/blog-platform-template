package com.example.blogplatform.images;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.config.GitService;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImageServiceTest {

    @TempDir
    Path temp;

    private ImageService service;
    private WorkspaceService workspace;
    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        root = TestFixtures.createWorkspace(temp);
        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(root.toString());
        props.setDataDir(temp.resolve("data").toString());
        workspace = new WorkspaceService(props);
        workspace.prepare();
        GitService git = new GitService(workspace);
        service = new ImageService(workspace, git, new ImageGitSyncService(workspace),
                new ImageReferenceIndex(workspace, props), props);
    }

    @Test
    void listsImagesWithDimensionsReferencesAndStats() {
        ImageModels.ImageListResponse list = service.list(null, "all", "name_asc", 1, 24);
        assertThat(list.total()).isEqualTo(3);
        assertThat(list.items()).extracting(ImageModels.ImageItem::path)
                .containsExactly("cover.png", "truly-unused.png", "unused.png");
        ImageModels.ImageItem cover = list.items().get(0);
        assertThat(cover.width()).isEqualTo(1);
        assertThat(cover.height()).isEqualTo(1);
        assertThat(cover.references()).isEqualTo(1);
        assertThat(cover.referencedBy()).containsExactly("content/posts/2025/hello-world.md");
        assertThat(cover.unused()).isFalse();
        assertThat(cover.url()).isEqualTo("https://images.example.com/images/cover.png");
        assertThat(cover.markdown()).startsWith("![cover.png](");
        assertThat(list.items().get(1).unused()).isTrue();
        assertThat(list.items().get(2).referencedBy()).containsExactly("app/friends.ts");
        assertThat(list.items().get(2).unused()).isFalse();
        assertThat(list.stats().referenced()).isEqualTo(2);
        assertThat(list.stats().unused()).isEqualTo(1);
        assertThat(list.folders()).contains("");
    }

    @Test
    void filtersByUnusedReferencedAndKeyword() {
        assertThat(service.list(null, "unused", null, 1, 24).items())
                .extracting(ImageModels.ImageItem::path).containsExactly("truly-unused.png");
        assertThat(service.list(null, "referenced", "name_asc", 1, 24).items())
                .extracting(ImageModels.ImageItem::path).containsExactly("cover.png", "unused.png");
        assertThat(service.list("truly", "all", null, 1, 24).total()).isEqualTo(1);
    }

    @Test
    void uploadValidatesMagicBytes() {
        MockMultipartFile fake = new MockMultipartFile("file", "evil.png", "image/png",
                "not an image".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.upload(fake, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("文件内容");
        MockMultipartFile exe = new MockMultipartFile("file", "evil.exe", "application/octet-stream",
                TestFixtures.tinyPng());
        assertThatThrownBy(() -> service.upload(exe, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("仅支持");
        MockMultipartFile empty = new MockMultipartFile("file", "empty.png", "image/png", new byte[0]);
        assertThatThrownBy(() -> service.upload(empty, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("请选择");
        MockMultipartFile mismatch = new MockMultipartFile("file", "fake.jpg", "image/jpeg",
                TestFixtures.tinyPng());
        assertThatThrownBy(() -> service.upload(mismatch, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("不符");
    }

    @Test
    void uploadDeduplicatesSameContentAndSuffixesDifferentContent() throws Exception {
        byte[] png = TestFixtures.tinyPng();
        MockMultipartFile first = new MockMultipartFile("file", "My Photo.png", "image/png", png);
        var uploaded = service.upload(first, "covers/2026-12");
        assertThat(uploaded.duplicate()).isFalse();
        assertThat(uploaded.item().path()).isEqualTo("covers/2026-12/My-Photo.png");
        assertThat(Files.exists(root.resolve("images/covers/2026-12/My-Photo.png"))).isTrue();

        var duplicate = service.upload(new MockMultipartFile("file", "My Photo.png", "image/png", png), "covers/2026-12");
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.item().path()).isEqualTo(uploaded.item().path());

        // Different bytes with the same original name get a short hash suffix.
        byte[] other = TestFixtures.tinyPng();
        other[other.length - 1] = (byte) (other[other.length - 1] ^ 0x01);
        // (Invalid CRC is fine for storage; dimension probing degrades gracefully.)
        var suffixed = service.upload(new MockMultipartFile("file", "My Photo.png", "image/png", other), "covers/2026-12");
        assertThat(suffixed.duplicate()).isFalse();
        assertThat(suffixed.item().path()).startsWith("covers/2026-12/My-Photo-").endsWith(".png");
    }

    @Test
    void rejectsUnsafeFoldersAndSanitizesNames() {
        byte[] png = TestFixtures.tinyPng();
        for (String folder : new String[]{"../evil", "a/../../b", "/abs", "bad folder", ".hidden"}) {
            assertThatThrownBy(() -> service.upload(
                    new MockMultipartFile("file", "a.png", "image/png", png), folder))
                    .as("folder %s", folder).isInstanceOf(ApiException.class);
        }
        var uploaded = service.upload(new MockMultipartFile("file", "../../头像 图(1).png", "image/png", png), "");
        assertThat(uploaded.item().path()).isEqualTo("头像-图-1.png");
        assertThat(uploaded.item().path()).doesNotContain("..");
    }

    @Test
    void deletingReferencedImageRequiresForce() throws Exception {
        assertThatThrownBy(() -> service.delete("cover.png", false))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.getCode()).isEqualTo("IMAGE_IN_USE");
                    assertThat(api.getDetails()).isInstanceOf(ImageModels.ImageReferenceDetails.class);
                });
        assertThat(Files.exists(root.resolve("images/cover.png"))).isTrue();

        var forced = service.delete("cover.png", true);
        assertThat(forced.deleted()).isTrue();
        assertThat(Files.exists(root.resolve("images/cover.png"))).isFalse();
        try (var stream = Files.walk(temp.resolve("data/trash"))) {
            assertThat(stream.anyMatch(p -> p.getFileName().toString().equals("cover.png"))).isTrue();
        }

        // Unreferenced images can be deleted without force.
        var normal = service.delete("truly-unused.png", false);
        assertThat(normal.deleted()).isTrue();
    }

    @Test
    void renamingReferencedImageMovesFileAndRewritesReferences() throws Exception {
        ImageModels.RenameResponse result = service.rename("cover.png", "cover-2026.png");

        assertThat(result.renamed()).isTrue();
        assertThat(result.oldPath()).isEqualTo("cover.png");
        assertThat(result.item().path()).isEqualTo("cover-2026.png");
        assertThat(result.item().name()).isEqualTo("cover-2026.png");
        assertThat(result.item().references()).isEqualTo(1);
        assertThat(result.item().referencedBy()).containsExactly("content/posts/2025/hello-world.md");
        assertThat(result.updatedReferences()).isEqualTo(2);
        assertThat(result.updatedFiles()).containsExactly("content/posts/2025/hello-world.md");
        assertThat(result.synced()).isFalse();
        assertThat(result.syncMessage()).contains("未检测到独立图床 Git 仓库");
        assertThat(Files.exists(root.resolve("images/cover.png"))).isFalse();
        assertThat(Files.exists(root.resolve("images/cover-2026.png"))).isTrue();

        String post = Files.readString(root.resolve("content/posts/2025/hello-world.md"));
        assertThat(post).contains("https://images.example.com/images/cover-2026.png");
        assertThat(post).doesNotContain("/images/cover.png");
    }

    @Test
    void renamePreservesReferencePrefixesAndUpdatesDraftsAndConfigs() throws Exception {
        Files.writeString(root.resolve("shared/post-images.ts"), """
                export const images = [
                  '/images/unused.png',
                  'images/unused.png',
                  'https://images.example.com/images/unused.png',
                  'unused.png',
                ];
                """, StandardCharsets.UTF_8);
        Path draft = workspace.draftsDir().resolve("2026/image-refs.md");
        Files.createDirectories(draft.getParent());
        Files.writeString(draft, """
                ![one](/images/unused.png)
                ![two](https://images.example.com/images/unused.png)
                """, StandardCharsets.UTF_8);

        ImageModels.RenameResponse result = service.rename("unused.png", "新 封面(1)");

        assertThat(result.renamed()).isTrue();
        assertThat(result.item().path()).isEqualTo("新-封面-1.png");
        assertThat(result.updatedReferences()).isEqualTo(7);
        assertThat(result.updatedFiles()).containsExactlyInAnyOrder(
                "drafts/2026/image-refs.md",
                "app/friends.ts",
                "shared/post-images.ts");
        assertThat(Files.exists(root.resolve("images/新-封面-1.png"))).isTrue();
        assertThat(Files.exists(root.resolve("images/unused.png"))).isFalse();

        assertThat(Files.readString(root.resolve("shared/post-images.ts")))
                .contains("'/images/新-封面-1.png'")
                .contains("'images/新-封面-1.png'")
                .contains("'https://images.example.com/images/新-封面-1.png'")
                .contains("'新-封面-1.png'")
                .doesNotContain("unused.png");
        assertThat(Files.readString(root.resolve("app/friends.ts")))
                .contains("https://images.example.com/images/新-封面-1.png");
        assertThat(Files.readString(draft))
                .contains("![one](/images/新-封面-1.png)")
                .contains("![two](https://images.example.com/images/新-封面-1.png)");
    }

    @Test
    void renameRejectsConflictExtensionChangeAndInvalidNames() throws Exception {
        String oldPost = Files.readString(root.resolve("content/posts/2025/hello-world.md"));

        assertThatThrownBy(() -> service.rename("cover.png", "unused.png"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.getStatus().value()).isEqualTo(409);
                    assertThat(api.getCode()).isEqualTo("IMAGE_NAME_CONFLICT");
                });
        assertThat(Files.exists(root.resolve("images/cover.png"))).isTrue();
        assertThat(Files.exists(root.resolve("images/unused.png"))).isTrue();
        assertThat(Files.readString(root.resolve("content/posts/2025/hello-world.md"))).isEqualTo(oldPost);

        assertThatThrownBy(() -> service.rename("cover.png", "cover.jpg"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("IMAGE_EXTENSION_CHANGE"));
        assertThatThrownBy(() -> service.rename("cover.png", "covers/cover.png"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INVALID_IMAGE_NAME"));
        assertThatThrownBy(() -> service.rename("cover.png", "   "))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INVALID_IMAGE_NAME"));
        assertThatThrownBy(() -> service.rename("../cover.png", "cover-new.png"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INVALID_PATH"));
        assertThatThrownBy(() -> service.rename("missing.png", "cover-new.png"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("IMAGE_NOT_FOUND"));

        ImageModels.RenameResponse unchanged = service.rename("cover.png", "cover.png");
        assertThat(unchanged.renamed()).isFalse();
        assertThat(unchanged.updatedReferences()).isZero();
        assertThat(unchanged.item().path()).isEqualTo("cover.png");
    }

    @Test
    void rawPathRejectsTraversalAndMissing() throws Exception {
        assertThatThrownBy(() -> service.rawFile("../../etc/passwd")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.rawFile("nope.png")).isInstanceOf(ApiException.class);
        Files.writeString(root.resolve("secret.png"), "secret");
        assertThatThrownBy(() -> service.rawFile("../secret.png")).isInstanceOf(ApiException.class);
        assertThat(service.rawFile("cover.png")).isEqualTo(root.resolve("images/cover.png"));
    }

    @Test
    void uploadRejectsOversizeFiles() {
        PlatformProperties small = new PlatformProperties();
        small.setWorkspaceRoot(root.toString());
        small.setDataDir(temp.resolve("data").toString());
        small.getUpload().setMaxFileSizeBytes(10);
        ImageService strict = new ImageService(workspace, new GitService(workspace),
                new ImageGitSyncService(workspace), new ImageReferenceIndex(workspace, small), small);
        MockMultipartFile big = new MockMultipartFile("file", "big.png", "image/png", TestFixtures.tinyPng());
        assertThatThrownBy(() -> strict.upload(big, ""))
                .isInstanceOf(ApiException.class).hasMessageContaining("不能超过");
    }

    @Test
    void defaultUploadLimitIsFiftyMegabytes() {
        assertThat(new PlatformProperties().getUpload().getMaxFileSizeBytes()).isEqualTo(50L * 1024 * 1024);
        assertThat(service.maxFileSizeBytes()).isEqualTo(50L * 1024 * 1024);
    }

    @Test
    void draftReferencesUseStableDraftLabelsOutsideTheBlogRepository() throws Exception {
        Path draft = workspace.draftsDir().resolve("2026/wip.md");
        Files.createDirectories(draft.getParent());
        Files.writeString(draft, "![x](https://images.example.com/images/truly-unused.png)\n", StandardCharsets.UTF_8);

        ImageModels.ImageListResponse list = service.list(null, "all", "name_asc", 1, 24);
        ImageModels.ImageItem draftImage = list.items().stream()
                .filter(item -> item.path().equals("truly-unused.png")).findFirst().orElseThrow();
        assertThat(draftImage.unused()).isFalse();
        assertThat(draftImage.referencedBy()).containsExactly("drafts/2026/wip.md");

        // No longer reported as unused once a draft references it.
        assertThat(service.list(null, "unused", null, 1, 24).items())
                .extracting(ImageModels.ImageItem::path).isEmpty();
    }
}
