package world.willfrog.alphafrogmicro.frontend.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditExportRequest;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.FetchApiException;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminAuditExportService;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Controller
@RequestMapping("/admin/console/audit-exports")
@RequiredArgsConstructor
@Slf4j
public class AdminConsoleAuditExportController {

    private final AdminUserAccessService adminUserAccessService;
    private final AdminAuditExportService adminAuditExportService;

    @PostMapping
    @ResponseBody
    public ResponseEntity<?> submit(Authentication authentication,
                                    @RequestBody(required = false) Map<String, Object> body) {
        AdminConsoleAccess access;
        try {
            access = adminUserAccessService.requireAdminWritePermission(authentication);
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        }
        try {
            OffsetDateTime rangeStart = parseTime(body, "rangeStart");
            OffsetDateTime rangeEnd = parseTime(body, "rangeEnd");
            String reason = body == null || body.get("reason") == null ? "" : String.valueOf(body.get("reason"));
            AdminAuditExportRequest request = adminAuditExportService.submit(access, rangeStart, rangeEnd, reason);
            return ResponseEntity.ok(adminAuditExportService.toMap(request));
        } catch (FetchApiException e) {
            return ResponseEntity.status(e.getHttpStatus()).body(errorBody(e.getErrorCode(), e.getMessage()));
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        } catch (Exception e) {
            log.error("提交审计导出申请失败", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", e.getMessage()));
        }
    }

    @GetMapping
    @ResponseBody
    public ResponseEntity<?> list(Authentication authentication,
                                  @org.springframework.web.bind.annotation.RequestParam(defaultValue = "1") int page,
                                  @org.springframework.web.bind.annotation.RequestParam(defaultValue = "20") int pageSize) {
        AdminConsoleAccess access;
        try {
            access = adminUserAccessService.requireConsoleRead(
                    authentication, RoleCapabilityDefaults.SECTION_FETCH_TASK);
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        }
        List<AdminAuditExportRequest> items = adminAuditExportService.list(access, page, pageSize);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("items", items.stream().map(adminAuditExportService::toMap).toList());
        payload.put("total", adminAuditExportService.count(access));
        payload.put("page", Math.max(page, 1));
        payload.put("pageSize", Math.min(Math.max(pageSize, 1), 100));
        return ResponseEntity.ok(payload);
    }

    @PostMapping("/{requestId}:approve")
    @ResponseBody
    public ResponseEntity<?> approve(Authentication authentication, @PathVariable String requestId) {
        AdminConsoleAccess access;
        try {
            access = adminUserAccessService.requireConsoleRead(
                    authentication, RoleCapabilityDefaults.SECTION_FETCH_TASK);
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        }
        try {
            AdminAuditExportRequest request = adminAuditExportService.approve(access, requestId);
            return ResponseEntity.ok(adminAuditExportService.toMap(request));
        } catch (FetchApiException e) {
            return ResponseEntity.status(e.getHttpStatus()).body(errorBody(e.getErrorCode(), e.getMessage()));
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        } catch (Exception e) {
            log.error("批准审计导出失败 requestId={}", requestId, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", e.getMessage()));
        }
    }

    @PostMapping("/{requestId}:reject")
    @ResponseBody
    public ResponseEntity<?> reject(Authentication authentication,
                                    @PathVariable String requestId,
                                    @RequestBody(required = false) Map<String, Object> body) {
        AdminConsoleAccess access;
        try {
            access = adminUserAccessService.requireConsoleRead(
                    authentication, RoleCapabilityDefaults.SECTION_FETCH_TASK);
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        }
        try {
            String reason = body == null || body.get("reason") == null ? "" : String.valueOf(body.get("reason"));
            AdminAuditExportRequest request = adminAuditExportService.reject(access, requestId, reason);
            return ResponseEntity.ok(adminAuditExportService.toMap(request));
        } catch (FetchApiException e) {
            return ResponseEntity.status(e.getHttpStatus()).body(errorBody(e.getErrorCode(), e.getMessage()));
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        } catch (Exception e) {
            log.error("拒绝审计导出失败 requestId={}", requestId, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", e.getMessage()));
        }
    }

    @GetMapping("/{requestId}/file")
    public ResponseEntity<?> download(Authentication authentication, @PathVariable String requestId) {
        AdminConsoleAccess access;
        try {
            access = adminUserAccessService.requireConsoleRead(
                    authentication, RoleCapabilityDefaults.SECTION_FETCH_TASK);
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        }
        try {
            AdminAuditExportRequest request = adminAuditExportService.requireDownloadable(access, requestId);
            FileSystemResource resource = new FileSystemResource(Path.of(request.getFilePath()));
            if (!resource.exists()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("NOT_FOUND", "导出文件不存在"));
            }
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"audit-export-" + request.getRequestId() + ".csv\"")
                    .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                    .body(resource);
        } catch (FetchApiException e) {
            return ResponseEntity.status(e.getHttpStatus()).body(errorBody(e.getErrorCode(), e.getMessage()));
        } catch (AdminAccessDeniedException e) {
            adminUserAccessService.auditReadDenied(access);
            return e.toResponse();
        } catch (Exception e) {
            log.error("下载审计导出失败 requestId={}", requestId, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", e.getMessage()));
        }
    }

    private OffsetDateTime parseTime(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(String.valueOf(body.get(key)));
        } catch (Exception e) {
            throw FetchApiException.badRequest("INVALID_REQUEST", "时间参数格式不正确");
        }
    }

    private Map<String, Object> errorBody(String errorCode, String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error == null ? "" : error);
        body.put("errorCode", errorCode == null ? "INTERNAL_ERROR" : errorCode);
        return body;
    }
}
