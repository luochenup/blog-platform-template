package com.example.blogplatform.audit;

import com.example.blogplatform.common.PageResponse;
import com.example.blogplatform.domain.AuditLog;
import com.example.blogplatform.domain.AuditLogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final AuditLogRepository repository;

    public AuditService(AuditLogRepository repository) {
        this.repository = repository;
    }

    public record AuditItem(Long id, Instant at, String actor, String action, String target, String detail) {
        public static AuditItem from(AuditLog entity) {
            return new AuditItem(entity.getId(), entity.getAt(), entity.getActor(), entity.getAction(),
                    entity.getTarget(), entity.getDetail());
        }
    }

    /** Never lets audit persistence break the primary business operation. */
    public void record(String actor, String action, String target, String detail) {
        try {
            AuditLog entry = new AuditLog();
            entry.setAt(Instant.now());
            entry.setActor(actor == null || actor.isBlank() ? "system" : actor);
            entry.setAction(action);
            entry.setTarget(truncate(target, 300));
            entry.setDetail(truncate(detail, 1000));
            repository.save(entry);
        } catch (Exception e) {
            log.warn("Failed to write audit log for {} {}: {}", action, target, e.getMessage());
        }
    }

    public PageResponse<AuditItem> list(int page, int size) {
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(1, page);
        Page<AuditLog> result = repository.findAllByOrderByAtDescIdDesc(PageRequest.of(safePage - 1, safeSize));
        List<AuditItem> items = result.getContent().stream().map(AuditItem::from).toList();
        return PageResponse.of(items, result.getTotalElements(), safePage, safeSize);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
