package world.willfrog.alphafrogmicro.frontend.controller;

import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchJobService;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchTaskService;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.FetchApiException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一入口抓取任务只读接口。不返回 {@code debugRequestsBase64}。
 */
@Controller
@RequestMapping("/admin/console")
@RequiredArgsConstructor
@Slf4j
public class AdminConsoleFetchController {

    private final AdminUserAccessService adminUserAccessService;
    private final AdminFetchJobService adminFetchJobService;
    private final AdminFetchTaskService adminFetchTaskService;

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
        ResponseEntity<?> denied = requireRead(authentication);
        if (denied != null) {
            return denied;
        }
        int actualPage = page == null || page < 1 ? 1 : page;
        int actualPageSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
        try {
            return ResponseEntity.ok(adminFetchJobService.listJobs(
                    status, mode, jobUuid, createdFrom, createdTo, actualPage, actualPageSize));
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (Exception e) {
            log.error("统一入口列出抓取批次失败", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to list jobs: " + e.getMessage()));
        }
    }

    @GetMapping("/fetch-jobs/{jobUuid}")
    @ResponseBody
    public ResponseEntity<?> getJobDetail(Authentication authentication, @PathVariable String jobUuid) {
        ResponseEntity<?> denied = requireRead(authentication);
        if (denied != null) {
            return denied;
        }
        if (jobUuid == null || jobUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_REQUEST", "jobUuid is required"));
        }
        try {
            Map<String, Object> detail = adminFetchJobService.getJobDetail(jobUuid);
            if (detail == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("NOT_FOUND", "Job not found"));
            }
            return ResponseEntity.ok(detail);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (Exception e) {
            log.error("统一入口读取批次详情失败 jobUuid={}", jobUuid, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to get job detail: " + e.getMessage()));
        }
    }

    @GetMapping("/fetch-jobs/{jobUuid}/status-summary")
    @ResponseBody
    public ResponseEntity<?> getJobStatusSummary(Authentication authentication, @PathVariable String jobUuid) {
        ResponseEntity<?> denied = requireRead(authentication);
        if (denied != null) {
            return denied;
        }
        if (jobUuid == null || jobUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_REQUEST", "jobUuid is required"));
        }
        try {
            Map<String, Object> summary = adminFetchJobService.getJobStatusSummary(jobUuid);
            if (summary == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("NOT_FOUND", "Job not found"));
            }
            return ResponseEntity.ok(summary);
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (Exception e) {
            log.error("统一入口读取批次状态失败 jobUuid={}", jobUuid, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to get status summary: " + e.getMessage()));
        }
    }

    @GetMapping("/fetch-tasks")
    @ResponseBody
    public ResponseEntity<?> listTasks(Authentication authentication,
                                       @RequestParam(required = false) String status,
                                       @RequestParam(required = false) String templateKey,
                                       @RequestParam(required = false) String taskUuid,
                                       @RequestParam(required = false) String jobUuid,
                                       @RequestParam(required = false) String taskName,
                                       @RequestParam(required = false) Integer taskSubType,
                                       @RequestParam(required = false) String sourceKind,
                                       @RequestParam(required = false) String createdFrom,
                                       @RequestParam(required = false) String createdTo,
                                       @RequestParam(required = false, defaultValue = "1") Integer page,
                                       @RequestParam(required = false, defaultValue = "20") Integer pageSize) {
        ResponseEntity<?> denied = requireRead(authentication);
        if (denied != null) {
            return denied;
        }
        int actualPage = page == null || page < 1 ? 1 : page;
        int actualPageSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
        Map<String, Object> result = adminFetchTaskService.listTasks(
                status, templateKey, taskUuid, jobUuid, taskName, taskSubType, sourceKind,
                createdFrom, createdTo, actualPage, actualPageSize);
        @SuppressWarnings("unchecked")
        List<AdminFetchTask> items = (List<AdminFetchTask>) result.get("items");
        List<Map<String, Object>> taskList = new ArrayList<>();
        if (items != null) {
            for (AdminFetchTask task : items) {
                Map<String, Object> map = convertTaskToMap(task, false);
                map.putAll(adminFetchTaskService.taskSummaryExtras(task));
                taskList.add(map);
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("items", taskList);
        payload.put("total", result.get("total"));
        payload.put("page", result.get("page"));
        payload.put("pageSize", result.get("pageSize"));
        payload.put("summary", result.get("summary"));
        return ResponseEntity.ok(payload);
    }

    @GetMapping("/fetch-tasks/{taskUuid}")
    @ResponseBody
    public ResponseEntity<?> getTaskDetail(Authentication authentication, @PathVariable String taskUuid) {
        ResponseEntity<?> denied = requireRead(authentication);
        if (denied != null) {
            return denied;
        }
        if (taskUuid == null || taskUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_REQUEST", "taskUuid is required"));
        }
        AdminFetchTask task = adminFetchTaskService.getTaskDetail(taskUuid);
        if (task == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("NOT_FOUND", "Task not found"));
        }
        Map<String, Object> map = convertTaskToMap(task, true);
        map.putAll(adminFetchTaskService.taskDetailExtras(task));
        return ResponseEntity.ok(map);
    }

    private ResponseEntity<?> requireRead(Authentication authentication) {
        try {
            adminUserAccessService.requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_FETCH_TASK);
            return null;
        } catch (AdminAccessDeniedException e) {
            return e.toResponse();
        }
    }

    private Map<String, Object> convertTaskToMap(AdminFetchTask task, boolean includeDetail) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskUuid", task.getTaskUuid());
        map.put("templateKey", task.getTemplateKey());
        map.put("taskName", task.getTaskName());
        map.put("taskSubType", task.getTaskSubType());
        map.put("status", task.getStatus());
        map.put("fetchedItemsCount", task.getFetchedItemsCount());
        map.put("message", task.getMessage());
        map.put("paramsSummary", task.getParamsSummary());
        map.put("createdBy", task.getCreatedBy());
        map.put("createdAt", task.getCreatedAt() == null ? null : task.getCreatedAt().toString());
        map.put("updatedAt", task.getUpdatedAt() == null ? null : task.getUpdatedAt().toString());
        map.put("finishedAt", task.getFinishedAt() == null ? null : task.getFinishedAt().toString());
        map.put("retryOfTaskUuid", task.getRetryOfTaskUuid());
        map.put("jobUuid", task.getJobUuid());
        map.put("sourceKind", task.getSourceKind());
        map.put("sourceIndex", task.getSourceIndex());
        map.put("taskSetMode", task.getTaskSetMode());
        if (includeDetail) {
            map.put("inputParams", parseJson(task.getInputParams()));
            map.put("dispatchPayload", parseJson(task.getDispatchPayload()));
        }
        return map;
    }

    private Object parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSONObject.parseObject(json);
        } catch (Exception e) {
            return json;
        }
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
