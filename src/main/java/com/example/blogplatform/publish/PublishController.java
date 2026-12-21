package com.example.blogplatform.publish;

import com.example.blogplatform.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/publish")
public class PublishController {

    private final PublishService publish;

    public PublishController(PublishService publish) {
        this.publish = publish;
    }

    @GetMapping("/state")
    public PublishModels.PublishState state() {
        return publish.state();
    }

    @GetMapping("/jobs")
    public PublishModels.JobListResponse jobs(@RequestParam(defaultValue = "1") int page,
                                              @RequestParam(defaultValue = "20") int size) {
        return publish.listJobs(page, size);
    }

    @GetMapping("/jobs/{id}")
    public PublishModels.PublishJobView job(@PathVariable long id) {
        return publish.getJob(id);
    }

    @GetMapping("/jobs/{id}/log")
    public PublishModels.LogChunk log(@PathVariable long id, @RequestParam(defaultValue = "0") long offset) {
        return publish.logChunk(id, offset);
    }

    /** Re-run the failure diagnosis (reads the job log, Git state and live site). */
    @PostMapping("/jobs/{id}/diagnose")
    public PublishModels.PublishJobView diagnose(@PathVariable long id) {
        return publish.diagnose(id);
    }

    /** Execute the repair action recommended by the diagnosis (read-only VERIFY or a confirmed PUBLISH). */
    @PostMapping("/jobs/{id}/repair")
    public ResponseEntity<PublishModels.RepairResponse> repair(@PathVariable long id,
                                                               @RequestBody(required = false) PublishModels.PublishRequest request,
                                                               Authentication authentication) {
        boolean includeOther = request != null && Boolean.TRUE.equals(request.includeOtherChanges());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(publish.repair(id, authentication.getName(), includeOther));
    }

    @PostMapping
    public ResponseEntity<PublishModels.StartResponse> start(@RequestBody(required = false) PublishModels.PublishRequest request,
                                                             Authentication authentication) {
        if (request == null) {
            throw ApiException.badRequest("INVALID_JOB_TYPE", "请指定任务类型");
        }
        PublishModels.StartResponse response = publish.start(request.type(), authentication.getName(),
                Boolean.TRUE.equals(request.includeOtherChanges()));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    @PostMapping("/jobs/{id}/cancel")
    public PublishModels.CancelResponse cancel(@PathVariable long id, Authentication authentication) {
        return publish.cancel(id, authentication.getName());
    }
}
