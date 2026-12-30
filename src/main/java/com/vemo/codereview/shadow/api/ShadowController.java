package com.vemo.codereview.shadow.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.vemo.codereview.common.model.ApiResponse;
import java.time.LocalDate;
import java.util.List;
import javax.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/shadow")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "code-reviewer.shadow.enabled", havingValue = "true")
public class ShadowController {
    private final ShadowProjectService projects;
    private final ShadowReportService reports;

    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping("/access")
    public ApiResponse<ShadowProjectService.Access> access() {
        return ApiResponse.success(projects.access());
    }

    @GetMapping("/projects")
    public ApiResponse<List<ShadowProjectService.Project>> projects() {
        return ApiResponse.success(projects.projects());
    }

    @PutMapping("/projects/{projectId}")
    public ApiResponse<Void> configure(@PathVariable long projectId, @RequestBody JsonNode body) {
        projects.configure(projectId, body);
        return ApiResponse.success(null);
    }

    @GetMapping("/comparisons")
    public ApiResponse<ShadowReportService.Page> comparisons(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int pageNo,
            @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.success(reports.comparisons(projectId, startDate, endDate, status, keyword, pageNo, pageSize));
    }

    @GetMapping("/comparisons/{id}")
    public ApiResponse<ShadowComparison> detail(@PathVariable long id, @RequestParam(required = false) String view) {
        return ApiResponse.success(reports.detail(id, view));
    }

    @GetMapping("/stats")
    public ApiResponse<ShadowReportService.Totals> stats(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        return ApiResponse.success(reports.stats(projectId, startDate, endDate));
    }
}

@RestController
@ConditionalOnProperty(name = "code-reviewer.shadow.enabled", havingValue = "false", matchIfMissing = true)
class ShadowDisabledController {
    @GetMapping("/api/shadow/access")
    public ApiResponse<ShadowProjectService.Access> access(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return ApiResponse.success(ShadowProjectService.Access.DISABLED);
    }
}
