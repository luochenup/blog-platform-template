package com.example.blogplatform.content;

import com.example.blogplatform.audit.AuditService;
import com.example.blogplatform.common.ApiException;
import com.example.blogplatform.common.PageResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api")
public class ArticleController {

    private final ArticleService articles;
    private final MarkdownService markdown;
    private final AuditService audit;

    public ArticleController(ArticleService articles, MarkdownService markdown, AuditService audit) {
        this.articles = articles;
        this.markdown = markdown;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ list / detail

    @GetMapping("/articles")
    public PageResponse<ArticleModels.ArticleSummary> list(
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String category,
            @RequestParam(defaultValue = "updated_desc") String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        List<ArticleModels.ArticleSummary> all = articles.list(status, q, category, sort);
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(1, page);
        int from = Math.min((safePage - 1) * safeSize, all.size());
        int to = Math.min(from + safeSize, all.size());
        return PageResponse.of(all.subList(from, to), all.size(), safePage, safeSize);
    }

    @GetMapping("/articles/{*id}")
    public ArticleModels.ArticleDetail detail(@PathVariable String id) {
        String normalized = normalizeCapturedId(id);
        return articles.getPublished(normalized);
    }

    @PutMapping("/articles/{*id}")
    public ArticleModels.ArticleDetail update(@PathVariable String id, @Valid @RequestBody ArticleModels.ArticleRequest request,
                                               Authentication authentication) {
        String normalized = normalizeCapturedId(id);
        ArticleModels.ArticleDetail detail = articles.updatePublished(normalized, request);
        audit.record(authentication.getName(), "ARTICLE_SAVE", normalized, "保存已发布文章《" + detail.title() + "》");
        return detail;
    }

    @DeleteMapping("/articles/{*id}")
    public ArticleModels.DeleteResponse delete(@PathVariable String id, Authentication authentication) {
        String normalized = normalizeCapturedId(id);
        ArticleModels.DeleteResponse response = articles.deletePublished(normalized);
        audit.record(authentication.getName(), "ARTICLE_DELETE", normalized, "删除已发布文章（已备份到回收目录）");
        return response;
    }

    // ------------------------------------------------------------------ unpublish (capture-all suffix)

    @PostMapping("/articles/**")
    public ArticleModels.UnpublishResponse unpublish(HttpServletRequest request, Authentication authentication) {
        String rest = capturedRest(request, "/api/articles/");
        if (!rest.endsWith("/unpublish")) {
            throw ApiException.notFound("NOT_FOUND", "接口不存在");
        }
        String id = rest.substring(0, rest.length() - "/unpublish".length());
        ArticleModels.UnpublishResponse response = articles.unpublish(id);
        audit.record(authentication.getName(), "ARTICLE_UNPUBLISH", response.draft().id(),
                "把文章《" + response.draft().title() + "》移入草稿箱");
        return response;
    }

    // ------------------------------------------------------------------ drafts

    @GetMapping("/drafts")
    public PageResponse<ArticleModels.ArticleSummary> listDrafts(
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "updated_desc") String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        List<ArticleModels.ArticleSummary> all = articles.list("draft", q, null, sort).stream()
                .filter(a -> "local".equals(a.origin())).toList();
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(1, page);
        int from = Math.min((safePage - 1) * safeSize, all.size());
        int to = Math.min(from + safeSize, all.size());
        return PageResponse.of(all.subList(from, to), all.size(), safePage, safeSize);
    }

    @GetMapping("/drafts/{*id}")
    public ArticleModels.ArticleDetail draftDetail(@PathVariable String id) {
        return articles.getDraft(normalizeCapturedId(id));
    }

    @PutMapping("/drafts/{*id}")
    public ArticleModels.ArticleDetail saveDraft(@PathVariable String id, @Valid @RequestBody ArticleModels.ArticleRequest request,
                                                  Authentication authentication) {
        String normalized = normalizeCapturedId(id);
        ArticleModels.ArticleDetail detail = articles.saveDraft(normalized, request);
        audit.record(authentication.getName(), "DRAFT_SAVE", detail.id(), "保存草稿《" + detail.title() + "》");
        return detail;
    }

    @DeleteMapping("/drafts/{*id}")
    public ArticleModels.DeleteResponse deleteDraft(@PathVariable String id, Authentication authentication) {
        String normalized = normalizeCapturedId(id);
        ArticleModels.DeleteResponse response = articles.deleteDraft(normalized);
        audit.record(authentication.getName(), "DRAFT_DELETE", normalized, "删除草稿（已备份到回收目录）");
        return response;
    }

    @PostMapping("/drafts/**")
    public ResponseEntity<ArticleModels.DraftPublishResponse> publishDraft(HttpServletRequest request,
                                                                           Authentication authentication) {
        String rest = capturedRest(request, "/api/drafts/");
        if (!rest.endsWith("/publish")) {
            throw ApiException.notFound("NOT_FOUND", "接口不存在");
        }
        String id = rest.substring(0, rest.length() - "/publish".length());
        ArticleModels.DraftPublishResponse response = articles.publishDraft(id);
        audit.record(authentication.getName(), "DRAFT_PUBLISH", response.article().id(),
                "把草稿《" + response.article().title() + "》发布到文章库（待上线）");
        return ResponseEntity.status(HttpStatus.OK).body(response);
    }

    // ------------------------------------------------------------------ misc

    @GetMapping("/taxonomy")
    public ArticleModels.Taxonomy taxonomy() {
        return articles.taxonomy();
    }

    @PostMapping("/preview")
    public ArticleModels.PreviewResponse preview(@Valid @RequestBody ArticleModels.PreviewRequest request) {
        return markdown.preview(request.body());
    }

    // ------------------------------------------------------------------ helpers

    private static String normalizeCapturedId(String captured) {
        if (captured == null) {
            return "";
        }
        String value = captured;
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        return UriUtils.decode(value, StandardCharsets.UTF_8);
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
