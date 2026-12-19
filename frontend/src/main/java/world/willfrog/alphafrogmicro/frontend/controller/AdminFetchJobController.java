package world.willfrog.alphafrogmicro.frontend.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchJobService;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.FetchApiException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * admin 抓取任务批次（Job）facade（13 个管理员接口中的批次相关部分）。
 *
 * <p>统一约定（impl-contract.md 第 5 节）：
 * <ul>
 *   <li>只有状态为 ACTIVE 的管理员可以访问，否则 403 {@code {"error":"Forbidden","errorCode":"FORBIDDEN"}}；</li>
 *   <li>业务错误统一 {@code {"error":"...","errorCode":"..."}} 错误体；</li>
 *   <li>创建批次必须带 {@code Idempotency-Key} 请求头（缺失/空白/超长 → 400 {@code IDEMPOTENCY_KEY_REQUIRED}）。</li>
 * </ul>
 * </p>
 */
@Controller
@RequestMapping("/admin")
@RequiredArgsConstructor
@Slf4j
public class AdminFetchJobController {

    private final AdminFetchJobService adminFetchJobService;
    private final AdminUserAccessService adminUserAccessService;
    private final UserDao userDao;

    @GetMapping("/fetch-catalog")
    @ResponseBody
    public ResponseEntity<?> getFetchCatalog(Authentication authentication) {
        if (!isAdmin(authentication)) {
            return forbidden();
        }
        return ResponseEntity.ok(adminFetchJobService.buildCatalog());
    }

    @PostMapping("/fetch-jobs:preview")
    @ResponseBody
    public ResponseEntity<?> previewJob(Authentication authentication,
                                        @RequestBody(required = false) Map<String, Object> requestBody) {
        if (!isAdmin(authentication)) {
            return forbidden();
        }
        if (requestBody == null) {
            return ResponseEntity.badRequest().body(Map.of("valid", false, "errors",
                    List.of(Map.of("path", "", "code", "EMPTY_BODY", "message", "Request body is required"))));
        }
        try {
            Map<String, Object> result = adminFetchJobService.previewJob(requestBody);
            return ResponseEntity.ok(result);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("valid", false, "errors",
                    List.of(Map.of("path", "", "code", "PREVIEW_ERROR", "message", e.getMessage() == null ? "" : e.getMessage()))));
        } catch (Exception e) {
            log.error("Failed to preview admin fetch job", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("valid", false, "errors",
                            List.of(Map.of("path", "", "code", "INTERNAL_ERROR",
                                    "message", e.getMessage() == null ? "" : e.getMessage()))));
        }
    }

    @PostMapping("/fetch-jobs")
    @ResponseBody
    public ResponseEntity<?> createJob(Authentication authentication,
                                       @RequestBody(required = false) Map<String, Object> requestBody,
                                       @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        User admin = currentAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        if (requestBody == null) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "Request body is required"));
        }
        String createdBy = admin.getUsername();
        String operatorId = admin.getUserId() == null ? createdBy : String.valueOf(admin.getUserId());
        try {
            Map<String, Object> result = adminFetchJobService.createJob(requestBody, createdBy, operatorId, idempotencyKey);
            return ResponseEntity.ok(result);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody("BAD_REQUEST", e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to create admin fetch job", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to create job: " + e.getMessage()));
        }
    }

    @GetMapping("/fetch-jobs")
    @ResponseBody
    public ResponseEntity<?> listJobs(Authentication authentication,
                                      @RequestParam(required = false) String status,
                                      @RequestParam(required = false) String mode,
                                      @RequestParam(required = false) String jobUuid,
                                      @RequestParam(required = false) String createdFrom,
                                      @RequestParam(required = false) String createdTo,
                                      @RequestParam(required = false, defaultValue = "1") Integer page,
                                      @RequestParam(required = false, defaultValue = "20") Integer pageSize) {
        if (!isAdmin(authentication)) {
            return forbidden();
        }
        int actualPage = page == null || page < 1 ? 1 : page;
        int actualPageSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
        try {
            Map<String, Object> result = adminFetchJobService.listJobs(
                    status, mode, jobUuid, createdFrom, createdTo, actualPage, actualPageSize);
            return ResponseEntity.ok(result);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (Exception e) {
            log.error("Failed to list admin fetch jobs", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to list jobs: " + e.getMessage()));
        }
    }

    @GetMapping("/fetch-jobs/{jobUuid}")
    @ResponseBody
    public ResponseEntity<?> getJobDetail(Authentication authentication,
                                          @PathVariable String jobUuid) {
        if (!isAdmin(authentication)) {
            return forbidden();
        }
        if (jobUuid == null || jobUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "jobUuid is required"));
        }
        try {
            Map<String, Object> detail = adminFetchJobService.getJobDetail(jobUuid);
            if (detail == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("JOB_NOT_FOUND", "Job not found"));
            }
            return ResponseEntity.ok(detail);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (Exception e) {
            log.error("Failed to get job detail jobUuid={}", jobUuid, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to get job detail: " + e.getMessage()));
        }
    }

    @GetMapping("/fetch-jobs/{jobUuid}/status-summary")
    @ResponseBody
    public ResponseEntity<?> getJobStatusSummary(Authentication authentication,
                                                 @PathVariable String jobUuid) {
        if (!isAdmin(authentication)) {
            return forbidden();
        }
        if (jobUuid == null || jobUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "jobUuid is required"));
        }
        try {
            Map<String, Object> summary = adminFetchJobService.getJobStatusSummary(jobUuid);
            if (summary == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("JOB_NOT_FOUND", "Job not found"));
            }
            return ResponseEntity.ok(summary);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (Exception e) {
            log.error("Failed to get job status summary jobUuid={}", jobUuid, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to get status summary: " + e.getMessage()));
        }
    }

    @PostMapping("/fetch-jobs/{jobUuid}:cancel")
    @ResponseBody
    public ResponseEntity<?> cancelJob(Authentication authentication,
                                       @PathVariable String jobUuid,
                                       @RequestBody(required = false) Map<String, Object> requestBody) {
        User admin = currentAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        if (jobUuid == null || jobUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "jobUuid is required"));
        }
        try {
            Map<String, Object> result = adminFetchJobService.cancelJob(jobUuid, requestBody, admin.getUsername());
            return ResponseEntity.ok(result);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody("BAD_REQUEST", e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to cancel job jobUuid={}", jobUuid, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to cancel: " + e.getMessage()));
        }
    }

    @DeleteMapping("/fetch-jobs/{jobUuid}")
    @ResponseBody
    public ResponseEntity<?> deleteJob(Authentication authentication,
                                       @PathVariable String jobUuid) {
        User admin = currentAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        if (jobUuid == null || jobUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "jobUuid is required"));
        }
        try {
            adminFetchJobService.deleteJob(jobUuid, admin.getUsername());
            return ResponseEntity.ok(Map.of("jobUuid", jobUuid, "deleted", true));
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody("BAD_REQUEST", e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to delete job jobUuid={}", jobUuid, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to delete: " + e.getMessage()));
        }
    }

    @PostMapping("/fetch-jobs/{jobUuid}:retry-failures")
    @ResponseBody
    public ResponseEntity<?> retryJobFailures(Authentication authentication,
                                              @PathVariable String jobUuid) {
        User admin = currentAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        if (jobUuid == null || jobUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "jobUuid is required"));
        }
        try {
            Map<String, Object> result = adminFetchJobService.retryJobFailures(jobUuid, admin.getUsername());
            return ResponseEntity.ok(result);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody("BAD_REQUEST", e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to retry job failures jobUuid={}", jobUuid, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to retry: " + e.getMessage()));
        }
    }

    // ==================== 私有方法 ====================

    private boolean isAdmin(Authentication authentication) {
        return adminUserAccessService.isActiveAdmin(authentication);
    }

    /** 返回当前启用管理员用户；非管理员或已停用返回 null。 */
    private User currentAdmin(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        List<User> users = userDao.getUserByUsername(authentication.getName());
        if (users == null || users.isEmpty()) {
            return null;
        }
        User user = users.get(0);
        if (user.getUserType() == null || user.getUserType() != 1127) {
            return null;
        }
        String status = user.getStatus();
        if (status == null || !"ACTIVE".equalsIgnoreCase(status.trim())) {
            return null;
        }
        return user;
    }

    private ResponseEntity<?> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody("FORBIDDEN", "Forbidden"));
    }

    private ResponseEntity<?> errorResponse(FetchApiException e) {
        return ResponseEntity.status(e.getHttpStatus()).body(errorBody(e.getErrorCode(), e.getMessage()));
    }

    private Map<String, Object> errorBody(String errorCode, String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error == null ? "" : error);
        body.put("errorCode", errorCode == null ? "INTERNAL_ERROR" : errorCode);
        return body;
    }
}
