package com.example.blogplatform.content;

import com.example.blogplatform.audit.AuditService;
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

/** 说说（生活手记）管理接口。数据位于博客工作区 content/novel/*.md。 */
@RestController
@RequestMapping("/api/moments")
public class MomentController {

    private final MomentService moments;
    private final AuditService audit;

    public MomentController(MomentService moments, AuditService audit) {
        this.moments = moments;
        this.audit = audit;
    }

    @GetMapping
    public MomentModels.MomentList list(@RequestParam(required = false) String q,
                                        @RequestParam(required = false) String tag,
                                        @RequestParam(defaultValue = "date_desc") String sort,
                                        @RequestParam(defaultValue = "1") int page,
                                        @RequestParam(defaultValue = "20") int size) {
        return moments.list(q, tag, sort, page, size);
    }

    @GetMapping("/{*id}")
    public MomentModels.Moment detail(@PathVariable String id) {
        return moments.get(normalize(id));
    }

    @PostMapping
    public ResponseEntity<MomentModels.Moment> create(@Valid @RequestBody MomentModels.MomentRequest request,
                                                      Authentication authentication) {
        MomentModels.Moment created = moments.create(request);
        audit.record(authentication.getName(), "MOMENT_CREATE", created.id(),
                "新建说说《" + label(created) + "》");
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/{*id}")
    public MomentModels.Moment update(@PathVariable String id, @Valid @RequestBody MomentModels.MomentRequest request,
                                      Authentication authentication) {
        String normalized = normalize(id);
        MomentModels.Moment updated = moments.update(normalized, request);
        audit.record(authentication.getName(), "MOMENT_SAVE", normalized, "保存说说《" + label(updated) + "》");
        return updated;
    }

    @DeleteMapping("/{*id}")
    public MomentModels.DeleteResponse delete(@PathVariable String id, Authentication authentication) {
        String normalized = normalize(id);
        MomentModels.DeleteResponse response = moments.delete(normalized);
        audit.record(authentication.getName(), "MOMENT_DELETE", normalized, "删除说说（已备份到回收目录）");
        return response;
    }

    private static String normalize(String captured) {
        if (captured == null) {
            return "";
        }
        String value = captured;
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        return UriUtils.decode(value, StandardCharsets.UTF_8);
    }

    private static String label(MomentModels.Moment moment) {
        String title = moment.title() == null ? "" : moment.title().strip();
        if (!title.isEmpty()) {
            return title.length() > 24 ? title.substring(0, 24) + "…" : title;
        }
        String content = moment.content() == null ? "" : moment.content().strip();
        return content.length() > 24 ? content.substring(0, 24) + "…" : content;
    }
}
