package com.example.blogplatform.imports;

import com.example.blogplatform.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

@RestController
@RequestMapping("/api/imports")
public class ImportController {

    private final ImportService imports;

    public ImportController(ImportService imports) {
        this.imports = imports;
    }

    /** Analyzes uploaded files / pasted text into a reviewable plan. Never writes to the blog workspace. */
    @PostMapping(value = "/analyze", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImportModels.ImportPlan analyze(@RequestParam(value = "files", required = false) List<MultipartFile> files,
                                           @RequestParam(value = "text", required = false) String text,
                                           @RequestParam(value = "options", required = false) String options) {
        return imports.analyze(files, text, options);
    }

    @PostMapping("/commit")
    public ImportModels.ImportResult commit(@RequestBody ImportModels.ImportCommitRequest request,
                                            Authentication authentication) {
        String actor = authentication == null ? "system" : authentication.getName();
        return imports.commit(request, actor);
    }

    @PostMapping("/discard")
    public ImportModels.DiscardResponse discard(@RequestBody ImportModels.DiscardRequest request) {
        if (request == null || request.batchId() == null || request.batchId().isBlank()) {
            throw ApiException.badRequest("IMPORT_BAD_REQUEST", "缺少批次编号 batchId");
        }
        return imports.discard(request.batchId());
    }

    @GetMapping("/history")
    public ImportModels.ImportHistoryResponse history(@RequestParam(defaultValue = "10") int limit) {
        return imports.history(limit);
    }

    /** Serves a staged image for preview inside the review step. Login is required (all /api/** is authenticated). */
    @GetMapping("/staging/{batchId}/asset/**")
    public ResponseEntity<Resource> stagingAsset(@PathVariable String batchId, HttpServletRequest request) {
        String rest = capturedRest(request, "/api/imports/staging/" + batchId + "/asset/");
        String relative = UriUtils.decode(rest, StandardCharsets.UTF_8);
        Path file = imports.stagingAsset(batchId, relative);
        if (file == null) {
            throw ApiException.notFound("IMPORT_ASSET_NOT_FOUND", "暂存图片不存在或批次已过期");
        }
        String contentType = probeContentType(file);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(30)).cachePrivate())
                .contentType(MediaType.parseMediaType(contentType));
        // Staged SVGs can never be trusted as active content.
        if (contentType.startsWith("image/svg")) {
            builder.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox");
        }
        try {
            builder.contentLength(Files.size(file));
        } catch (Exception ignored) {
        }
        return builder.body(new FileSystemResource(file));
    }

    private static String probeContentType(Path file) {
        try {
            String type = Files.probeContentType(file);
            if (type != null && type.startsWith("image/")) {
                return type;
            }
        } catch (Exception ignored) {
        }
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".avif")) return "image/avif";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".ico")) return "image/x-icon";
        if (name.endsWith(".bmp")) return "image/bmp";
        return "image/jpeg";
    }

    private static String capturedRest(HttpServletRequest request, String prefix) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        String decoded = UriUtils.decode(uri, StandardCharsets.UTF_8);
        if (!decoded.startsWith(prefix)) {
            throw ApiException.notFound("NOT_FOUND", "接口不存在");
        }
        return decoded.substring(prefix.length());
    }
}
