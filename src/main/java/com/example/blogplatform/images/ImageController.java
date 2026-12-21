package com.example.blogplatform.images;

import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/images")
public class ImageController {

    private final ImageService images;
    private final AuditService audit;

    public ImageController(ImageService images, AuditService audit) {
        this.images = images;
        this.audit = audit;
    }

    @GetMapping
    public ImageModels.ImageListResponse list(
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "all") String filter,
            @RequestParam(defaultValue = "modified_desc") String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "24") int size) {
        return images.list(q, filter, sort, page, size);
    }

    @PostMapping
    public ResponseEntity<ImageModels.UploadResponse> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "folder", required = false) String folder,
            Authentication authentication) {
        ImageModels.UploadResponse response = images.upload(file, folder);
        audit.record(authentication.getName(), "IMAGE_UPLOAD", response.item().path(),
                (response.duplicate() ? "复用已有图片：" : "上传图片：") + response.originalName());
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @DeleteMapping
    public ImageModels.DeleteResponse delete(@RequestParam String path,
                                             @RequestParam(defaultValue = "false") boolean force,
                                             Authentication authentication) {
        ImageModels.DeleteResponse response = images.delete(path, force);
        audit.record(authentication.getName(), "IMAGE_DELETE", response.path(),
                force ? "强制删除图片（已备份）" : "删除未被引用图片（已备份）");
        return response;
    }

    @PatchMapping
    public ImageModels.RenameResponse rename(
            @RequestParam String path,
            @RequestBody(required = false) ImageModels.RenameRequest request,
            Authentication authentication) {
        ImageModels.RenameResponse response = images.rename(
                path, request == null ? null : request.name());
        if (response.renamed()) {
            StringBuilder detail = new StringBuilder()
                    .append("重命名图片：")
                    .append(response.oldPath())
                    .append(" → ")
                    .append(response.item().path());
            if (response.updatedReferences() > 0) {
                detail.append("；同步更新 ")
                        .append(response.updatedReferences())
                        .append(" 处引用（")
                        .append(response.updatedFiles().size())
                        .append(" 个文件）");
            }
            audit.record(authentication.getName(), "IMAGE_RENAME",
                    response.item().path(), detail.toString());
        }
        return response;
    }

    @GetMapping("/raw")
    public ResponseEntity<Resource> raw(@RequestParam String path) {
        Path file = images.rawFile(path);
        Resource resource = new FileSystemResource(file);
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(ImageService.contentType(file));
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .contentType(mediaType)
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate())
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header("X-Content-Type-Options", "nosniff");
        try {
            builder.contentLength(Files.size(file));
        } catch (Exception ignored) {
        }
        if (mediaType.toString().startsWith("image/svg")) {
            builder.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox");
        }
        return builder.body(resource);
    }
}
