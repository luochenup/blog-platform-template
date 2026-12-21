package com.example.blogplatform.setup;

import com.example.blogplatform.TestFixtures;
import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.config.*;
import com.example.blogplatform.images.ImageReferenceIndex;
import com.example.blogplatform.publish.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ImageRepositoryConnectionTest {
    @TempDir Path temp;
    WorkspaceService workspace; Path images; Path imageSource;
    ImageReferenceIndex references=mock(ImageReferenceIndex.class);
    InstanceController controller; PublishService publish;
    @BeforeEach void setup() throws Exception {
        Path root=TestFixtures.createWorkspace(temp);
        images=root.resolve("images");
        try(var files=Files.list(images)) { for(Path file:files.toList()) Files.delete(file); }
        imageSource=temp.resolve("source"); Files.createDirectories(imageSource);
        Files.writeString(imageSource.resolve("sample.png"),"sample image content");
        TestFixtures.run(imageSource,"git","init","-b","main");
        TestFixtures.run(imageSource,"git","add",".");
        TestFixtures.run(imageSource,"git","-c","user.name=Test","-c","user.email=test@example.com","-c","commit.gpgsign=false","commit","-qm","image");
        PlatformProperties props=new PlatformProperties(); props.setWorkspaceRoot(root.toString()); props.setDataDir(temp.resolve("data").toString());
        workspace=new WorkspaceService(props); workspace.prepare();
        publish=mock(PublishService.class,RETURNS_DEEP_STUBS);
        controller=new InstanceController(props,workspace,publish,references,mock(AuditService.class),new ObjectMapper()) {
            @Override String run(Path dir,String...args) throws Exception {
                if(args[0].equals("clone")) { args=args.clone(); args[args.length-2]=imageSource.toString(); }
                return super.run(dir,args);
            }
        };
    }
    InstanceController.CloneRequest request() { return new InstanceController.CloneRequest("https://github.com/example/images.git","main"); }
    @Test void cloneConnectsAnIndependentRepositoryAndInvalidatesImageIndex() throws Exception {
        controller.cloneImages(request());
        assertThat(Files.readString(images.resolve("sample.png"))).isEqualTo("sample image content");
        assertThat(Files.isDirectory(images.resolve(".git"))).isTrue();
        assertThat(controller.imageRepository().get("independent")).isEqualTo(true);
        verify(references).invalidate();
    }
    @Test void populatedImagesAndExistingRepositoryAreNeverReplaced() throws Exception {
        Files.writeString(images.resolve("keep.png"),"keep");
        assertThatThrownBy(()->controller.cloneImages(request())).hasMessageContaining("已有");
        assertThat(Files.readString(images.resolve("keep.png"))).isEqualTo("keep");
        verifyNoInteractions(references);
    }
    @Test void failedCloneLeavesEmptyImagesAndNoTemporaryDirectories() throws Exception {
        assertThatThrownBy(()->controller.cloneImages(new InstanceController.CloneRequest(request().repository(),"missing"))).hasMessageContaining("Git 操作失败");
        try(var files=Files.list(images)) { assertThat(files.toList()).isEmpty(); }
        try(var files=Files.list(workspace.root())) { assertThat(files.map(p->p.getFileName().toString()).toList()).noneMatch(n->n.startsWith(".images-clone-")); }
    }
    @Test void activePublishPreventsRepositoryChanges() throws Exception {
        when(publish.state().running()).thenReturn(true);
        assertThatThrownBy(()->controller.cloneImages(request())).hasMessageContaining("当前发布任务");
        try(var files=Files.list(images)) { assertThat(files.toList()).isEmpty(); }
    }
    @Test void credentialBearingUrlsAndSymlinkDirectoriesAreRejected() throws Exception {
        assertThatThrownBy(()->controller.cloneImages(new InstanceController.CloneRequest("https://secret@github.com/example/images","main"))).hasMessageContaining("不含令牌");
        Files.delete(images); Files.createSymbolicLink(images,imageSource);
        assertThatThrownBy(()->controller.cloneImages(request())).hasMessageContaining("不可替换");
        assertThat(Files.readString(imageSource.resolve("sample.png"))).isEqualTo("sample image content");
    }
}
