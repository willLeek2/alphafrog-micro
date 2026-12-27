package world.willfrog.alphafrogmicro.frontend.controller;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminOperationAuditService;
import world.willfrog.alphafrogmicro.frontend.service.trace.AgentRunTraceQueryException;
import world.willfrog.alphafrogmicro.frontend.service.trace.AgentRunTraceQueryParams;
import world.willfrog.alphafrogmicro.frontend.service.trace.AgentRunTraceReadService;

import java.util.LinkedHashMap;
import java.util.Map;

@Controller
@RequestMapping("/admin/console/agent-runs")
@RequiredArgsConstructor
@Slf4j
public class AdminConsoleRunTraceController {

    private final AdminUserAccessService adminUserAccessService;
    private final AgentRunTraceReadService agentRunTraceReadService;
    private final AdminOperationAuditService adminOperationAuditService;

    @GetMapping
    @ResponseBody
    public ResponseEntity<?> list(Authentication authentication, HttpServletRequest request) {
        AdminConsoleAccess access = requireRead(authentication);
        Map<String, String[]> params = request.getParameterMap();
        String status = AgentRunTraceQueryParams.optionalStatus(params);
        String userId = AgentRunTraceQueryParams.optionalText(params, "userId", 1, 64);
        long page = AgentRunTraceQueryParams.requiredLong(params, "page", 1L, 1L, Long.MAX_VALUE);
        long pageSize = AgentRunTraceQueryParams.requiredLong(params, "pageSize", 20L, 1L, 100L);
        long days = AgentRunTraceQueryParams.days(params);
        Boolean traceIncomplete = AgentRunTraceQueryParams.optionalExactBoolean(params, "traceIncomplete");
        boolean canViewTraceBodies = canViewTraceBodies(access);
        return ResponseEntity.ok(agentRunTraceReadService.listRuns(
                status, userId, page, pageSize, days, traceIncomplete, canViewTraceBodies));
    }

    @GetMapping("/{runId}")
    @ResponseBody
    public ResponseEntity<?> summary(
            Authentication authentication,
            @PathVariable String runId
    ) {
        AdminConsoleAccess access = requireRead(authentication);
        String normalizedRunId = AgentRunTraceQueryParams.requireRunId(runId);
        boolean canViewTraceBodies = canViewTraceBodies(access);
        Map<String, Object> payload = agentRunTraceReadService.getSummary(normalizedRunId, canViewTraceBodies);
        recordSuccess(
                access,
                AdminOperationActions.RUN_TRACE_VIEW,
                normalizedRunId,
                Map.of("bodyAccess", canViewTraceBodies ? "FULL" : "METADATA_ONLY"));
        return ResponseEntity.ok(payload);
    }

    @GetMapping("/{runId}/events")
    @ResponseBody
    public ResponseEntity<?> events(
            Authentication authentication,
            @PathVariable String runId,
            HttpServletRequest request
    ) {
        AdminConsoleAccess access = requireRead(authentication);
        String normalizedRunId = AgentRunTraceQueryParams.requireRunId(runId);
        Map<String, String[]> params = request.getParameterMap();
        long afterSeq = AgentRunTraceQueryParams.requiredLong(params, "afterSeq", 0L, 0L, Long.MAX_VALUE);
        long limit = AgentRunTraceQueryParams.requiredLong(params, "limit", 200L, 1L, 500L);
        return ResponseEntity.ok(agentRunTraceReadService.listEvents(
                normalizedRunId, afterSeq, limit, canViewTraceBodies(access)));
    }

    @GetMapping("/{runId}/trace-calls")
    @ResponseBody
    public ResponseEntity<?> traceCalls(
            Authentication authentication,
            @PathVariable String runId,
            HttpServletRequest request
    ) {
        AdminConsoleAccess access = requireRead(authentication);
        String normalizedRunId = AgentRunTraceQueryParams.requireRunId(runId);
        Map<String, String[]> params = request.getParameterMap();
        String afterTraceId = AgentRunTraceQueryParams.single(params, "afterTraceId");
        String afterCallSeqRaw = AgentRunTraceQueryParams.single(params, "afterCallSeq");
        Long afterCallSeq = null;
        if ((afterTraceId == null) != (afterCallSeqRaw == null)) {
            throw AgentRunTraceQueryException.invalidArgument("翻页游标必须同时提供");
        }
        if (afterTraceId != null) {
            if (afterTraceId.length() < 1 || afterTraceId.length() > 256) {
                throw AgentRunTraceQueryException.invalidArgument("afterTraceId 长度必须为 1 到 256");
            }
            afterCallSeq = AgentRunTraceQueryParams.parseLong("afterCallSeq", afterCallSeqRaw, 0L, Long.MAX_VALUE);
        }
        long limit = AgentRunTraceQueryParams.requiredLong(params, "limit", 50L, 1L, 100L);
        return ResponseEntity.ok(agentRunTraceReadService.listTraceCalls(
                normalizedRunId, afterCallSeq, afterTraceId, limit, canViewTraceBodies(access)));
    }

    @GetMapping("/{runId}/trace-call")
    @ResponseBody
    public ResponseEntity<?> traceCall(
            Authentication authentication,
            @PathVariable String runId,
            HttpServletRequest request
    ) {
        AdminConsoleAccess access = requireRead(authentication);
        String normalizedRunId = AgentRunTraceQueryParams.requireRunId(runId);
        Map<String, String[]> params = request.getParameterMap();
        String traceId = AgentRunTraceQueryParams.requireTraceId(params);
        boolean includeThinking = AgentRunTraceQueryParams.requiredExactBoolean(params, "includeThinking", false);
        boolean canViewTraceBodies = canViewTraceBodies(access);
        if (includeThinking && !canViewTraceBodies) {
            adminUserAccessService.auditReadDenied(access);
            return AdminAccessDeniedException.thinkingNotAllowed().toResponse();
        }
        Map<String, Object> payload = agentRunTraceReadService.getTraceCall(
                normalizedRunId, traceId, includeThinking, canViewTraceBodies);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("bodyAccess", canViewTraceBodies ? "FULL" : "METADATA_ONLY");
        detail.put("traceId", traceId);
        detail.put("includeThinking", includeThinking);
        recordSuccess(access, AdminOperationActions.RUN_TRACE_CALL_VIEW, normalizedRunId, detail);
        return ResponseEntity.ok(payload);
    }

    @ExceptionHandler(AdminAccessDeniedException.class)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> handleAccessDenied(AdminAccessDeniedException error) {
        return error.toResponse();
    }

    @ExceptionHandler(AgentRunTraceQueryException.class)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> handleQuery(AgentRunTraceQueryException error) {
        return error.toResponse();
    }

    @ExceptionHandler(Exception.class)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception error) {
        log.error("运行轨迹查询失败", error);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "运行轨迹查询失败");
        body.put("errorCode", "INTERNAL_ERROR");
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }

    private AdminConsoleAccess requireRead(Authentication authentication) {
        return adminUserAccessService.requireConsoleRead(
                authentication, RoleCapabilityDefaults.SECTION_RUN_TRACE);
    }

    private void recordSuccess(
            AdminConsoleAccess access,
            String action,
            String runId,
            Map<String, Object> detail
    ) {
        try {
            adminOperationAuditService.record(
                    AdminOperationAuditService.userIdOf(access.user()),
                    AdminOperationAuditService.usernameOf(access.user()),
                    AdminOperationActions.ENTRY_CONSOLE,
                    action,
                    AdminOperationActions.TARGET_AGENT_RUN,
                    runId,
                    AdminOperationActions.RESULT_SUCCESS,
                    detail);
        } catch (RuntimeException e) {
            log.error("运行轨迹成功审计失败 action={} runId={}", action, runId, e);
        }
    }

    static boolean canViewTraceBodies(AdminConsoleAccess access) {
        return access != null
                && access.user() != null
                && UserCapabilities.INTERNAL_ADMIN_ROLE_KEY.equals(access.user().getRoleKey());
    }
}
