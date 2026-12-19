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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchTaskService;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.FetchApiException;
import world.willfrog.alphafrogmicro.frontend.service.FetchTaskDebugService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * admin 抓取任务专用 facade（叶子任务级别）。
 *
 * <p>统一约定：只有状态为 ACTIVE 的管理员可以访问，否则 403
 * {@code {"error":"Forbidden","errorCode":"FORBIDDEN"}}；错误体统一 {@code {"error","errorCode"}}。</p>
 */
@Controller
@RequestMapping("/admin/fetch-tasks")
@RequiredArgsConstructor
@Slf4j
public class AdminFetchTaskController {

    private final AdminFetchTaskService adminFetchTaskService;
    private final AdminUserAccessService adminUserAccessService;
    private final UserDao userDao;
    private final FetchTaskDebugService fetchTaskDebugService;

    @PostMapping
    @ResponseBody
    public ResponseEntity<?> createTask(Authentication authentication,
                                        @RequestBody(required = false) Map<String, Object> requestBody) {
        User admin = currentAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        if (requestBody == null) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "Request body is required"));
        }
        String templateKey = getString(requestBody, "templateKey");
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) requestBody.get("params");
        if (templateKey == null || templateKey.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "templateKey is required"));
        }
        String createdBy = admin.getUsername();
        try {
            AdminFetchTask task = adminFetchTaskService.createTask(templateKey, params, createdBy);
            return ResponseEntity.ok(Map.of(
                    "task", convertTaskToMap(task, false),
                    "message", "Task creation request received and is being processed."
            ));
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to create admin fetch task", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to create task: " + e.getMessage()));
        }
    }

    @GetMapping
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
        if (!isAdmin(authentication)) {
            return forbidden();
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
            for (AdminFetchTask t : items) {
                Map<String, Object> m = convertTaskToMap(t, false);
                m.putAll(adminFetchTaskService.taskSummaryExtras(t));
                taskList.add(m);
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

    @GetMapping("/{taskUuid}")
    @ResponseBody
    public ResponseEntity<?> getTaskDetail(Authentication authentication,
                                           @PathVariable String taskUuid) {
        if (!isAdmin(authentication)) {
            return forbidden();
        }
        if (taskUuid == null || taskUuid.isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "taskUuid is required"));
        }
        AdminFetchTask task = adminFetchTaskService.getTaskDetail(taskUuid);
        if (task == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("TASK_NOT_FOUND", "Task not found"));
        }
        Map<String, Object> map = convertTaskToMap(task, true);
        map.putAll(adminFetchTaskService.taskDetailExtras(task));
        String debugBase64 = fetchTaskDebugService.getDebugRequestsBase64(taskUuid);
        if (debugBase64 != null) {
            map.put("debugRequestsBase64", debugBase64);
        }
        return ResponseEntity.ok(map);
    }

    @PostMapping(":retry")
    @ResponseBody
    public ResponseEntity<?> retryTasks(Authentication authentication,
                                        @RequestBody(required = false) Map<String, Object> requestBody) {
        User admin = currentAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        if (requestBody == null) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "Request body is required"));
        }
        Object rawList = requestBody.get("taskUuids");
        if (!(rawList instanceof List<?> rawUuids) || rawUuids.isEmpty()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "taskUuids is required"));
        }
        List<String> taskUuids = new ArrayList<>();
        for (Object o : rawUuids) {
            if (o != null) {
                taskUuids.add(String.valueOf(o));
            }
        }
        if (taskUuids.isEmpty()) {
            return ResponseEntity.badRequest().body(errorBody("INVALID_PARAM", "taskUuids is required"));
        }
        try {
            List<Map<String, Object>> results = adminFetchTaskService.retryTasks(taskUuids, admin.getUsername());
            return ResponseEntity.ok(Map.of("results", results));
        } catch (FetchApiException e) {
            return errorResponse(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody("BAD_REQUEST", e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to retry admin fetch tasks", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("INTERNAL_ERROR", "Failed to retry tasks: " + e.getMessage()));
        }
    }

    // ==================== 私有方法 ====================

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
        map.put("createdAt", formatOffsetDateTime(task.getCreatedAt()));
        map.put("updatedAt", formatOffsetDateTime(task.getUpdatedAt()));
        map.put("finishedAt", formatOffsetDateTime(task.getFinishedAt()));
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

    private String formatOffsetDateTime(java.time.OffsetDateTime dateTime) {
        if (dateTime == null) {
            return null;
        }
        return dateTime.toString();
    }

    private boolean isAdmin(Authentication authentication) {
        return adminUserAccessService.isActiveAdmin(authentication);
    }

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

    private String getString(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? null : value.toString();
    }
}
