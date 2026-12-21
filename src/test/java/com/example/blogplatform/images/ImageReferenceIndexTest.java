package com.example.blogplatform.images;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.config.PlatformProperties;
import com.example.blogplatform.config.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ImageReferenceIndexTest {

    @TempDir
    Path temp;

    private Path root;
    private ImageReferenceIndex index;

    @BeforeEach
    void setUp() throws Exception {
        root = TestFixtures.createWorkspace(temp);
        PlatformProperties props = new PlatformProperties();
        props.setWorkspaceRoot(root.toString());
        props.setDataDir(temp.resolve("data").toString());
        WorkspaceService workspace = new WorkspaceService(props);
        workspace.prepare();
        index = new ImageReferenceIndex(workspace, props);
    }

    @Test
    void planRenamePreservesUrlPrefixesAndEncoding() throws Exception {
        Path post = root.resolve("content/posts/2025/encoded.md");
        Files.writeString(post, """
                ![public](https://images.example.com/images/My%20Image.png)
                ![relative](/images/My%20Image.png)
                ![images](images/My%20Image.png)
                ![bare](My%20Image.png)
                ![other](https://images.example.com/images/Other.png)
                """, StandardCharsets.UTF_8);

        ImageReferenceIndex.RenamePlan plan = index.planRename("My Image.png", "New Name.png");

        assertThat(plan.updatedReferences()).isEqualTo(4);
        assertThat(plan.files()).containsExactly("content/posts/2025/encoded.md");
        String updated = plan.replacements().get(0).updatedContent();
        assertThat(updated)
                .contains("![public](https://images.example.com/images/New%20Name.png)")
                .contains("![relative](/images/New%20Name.png)")
                .contains("![images](images/New%20Name.png)")
                .contains("![bare](New%20Name.png)")
                .contains("![other](https://images.example.com/images/Other.png)")
                .doesNotContain("My%20Image.png");
    }

    @Test
    void planRenameOnlyRewritesExactImagePath() throws Exception {
        Path post = root.resolve("content/posts/2025/exact.md");
        Files.writeString(post, """
                ![exact](https://images.example.com/images/subject.png)
                ![similar](https://images.example.com/images/subject.png2)
                ![other](https://images.example.com/images/my-subject.png)
                """, StandardCharsets.UTF_8);

        ImageReferenceIndex.RenamePlan plan = index.planRename("subject.png", "hero.png");

        assertThat(plan.updatedReferences()).isEqualTo(1);
        String updated = plan.replacements().get(0).updatedContent();
        assertThat(updated)
                .contains("![exact](https://images.example.com/images/hero.png)")
                .contains("![similar](https://images.example.com/images/subject.png2)")
                .contains("![other](https://images.example.com/images/my-subject.png)");
    }
}
