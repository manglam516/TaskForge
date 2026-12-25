package com.taskforge.jobs;

import java.security.Principal;
import java.util.Collections;

import com.taskforge.api.Page;
import com.taskforge.api.Problem;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/jobs")
class JobController {
    private final JobService jobs;

    JobController(JobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping
    ResponseEntity<Job.Summary> submit(Principal principal, @RequestBody JsonNode body, HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        String key = keys.isEmpty() ? null : keys.getFirst();
        if (keys.size() > 1 || key != null && !key.matches("[!-~]{1,128}")) {
            throw Problem.invalid("Expected one key of 1–128 visible ASCII characters.");
        }
        var result = jobs.submit(Long.parseLong(principal.getName()), Submission.parse(body), key);
        return ResponseEntity.status(result.created() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(result.job());
    }

    @GetMapping
    Page<Job.Summary> list(Principal principal, @ModelAttribute JobService.Filters filters) {
        return jobs.list(Long.parseLong(principal.getName()), filters, false);
    }

    @GetMapping("/{id}")
    Job.Detail detail(Principal principal, @PathVariable long id) {
        return jobs.detail(id, Long.parseLong(principal.getName()));
    }

    @PostMapping("/{id}/cancel")
    Job.Summary cancel(Principal principal, @PathVariable long id) {
        return jobs.cancel(id, Long.parseLong(principal.getName()));
    }

    @PostMapping("/{id}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Job.Summary replay(Principal principal, @PathVariable long id) {
        return jobs.replay(id, Long.parseLong(principal.getName()));
    }

    @GetMapping("/{id}/attempts")
    Page<JobService.Attempt> attempts(Principal principal, @PathVariable long id,
                                      @RequestParam(defaultValue = "0") int offset,
                                      @RequestParam(defaultValue = "20") int limit) {
        return jobs.attempts(id, Long.parseLong(principal.getName()), offset, limit);
    }

    @GetMapping("/{id}/result")
    JobService.Result result(Principal principal, @PathVariable long id) {
        return jobs.result(id, Long.parseLong(principal.getName()));
    }
}
