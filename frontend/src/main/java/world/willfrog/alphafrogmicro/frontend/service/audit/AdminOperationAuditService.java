package world.willfrog.alphafrogmicro.frontend.service.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminOperationAuditDao;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationAuditLog;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleConfig;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleSettings;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 人工操作审计写入入口。抓取写操作与本服务插入共用调用方事务；
 * 跨服务的发起运行、导出由调用方在业务成功后再调用本服务。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdminOperationAuditService {

    public static final String AUDIT_WRITE_FAILED_AFTER_SUCCESS =
            "操作已生效，审计记录写入失败，需人工核对";

    private static final List<String> SENSITIVE_KEYS = List.of(
            "password", "token", "authorization", "apiKey", "api_key", "secret", "magic_password");

    private final AdminOperationAuditDao auditDao;
    private final AdminConsoleConfig adminConsoleConfig;
    private final UserDao userDao;
    private final ObjectMapper objectMapper;

    public void record(
            String operatorId,
            String operatorUsername,
            String entry,
            String action,
            String targetType,
            String targetId,
            String result,
            Map<String, Object> detail
    ) {
        AdminConsoleSettings settings = adminConsoleConfig.current();
        OffsetDateTime now = OffsetDateTime.now();
        AdminOperationAuditLog row = new AdminOperationAuditLog();
        row.setAuditId(newAuditId());
        row.setOperatorId(operatorId == null || operatorId.isBlank() ? "" : operatorId);
        row.setOperatorUsername(operatorUsername == null || operatorUsername.isBlank() ? "" : operatorUsername);
        row.setEntry(entry == null || entry.isBlank() ? AdminOperationActions.ENTRY_ADMIN : entry);
        row.setAction(action);
        row.setTargetType(targetType);
        row.setTargetId(targetId == null ? "" : targetId);
        row.setResult(result);
        row.setDetailJson(serializeDetail(detail));
        row.setRetentionDays(settings.auditRetentionDays());
        row.setExpireAt(now.plusDays(settings.auditRetentionDays()));
        row.setCreatedAt(now);
        auditDao.insert(row);
    }

    public void recordWriteDenied(User user, String intendedAction, String targetType, String targetId) {
        recordDenied(user, intendedAction, targetType, targetId, AdminOperationActions.WRITE_DENIED);
    }

    public void recordReadDenied(User user, String intendedAction, String targetType, String targetId) {
        recordDenied(user, intendedAction, targetType, targetId, AdminOperationActions.READ_DENIED);
    }

    private void recordDenied(User user, String intendedAction, String targetType, String targetId,
                              String deniedReason) {
        Map<String, Object> detail = requestContextDetail();
        detail.put("deniedReason", deniedReason);
        String action = (intendedAction == null || intendedAction.isBlank()) ? deniedReason : intendedAction;
        record(
                userIdOf(user),
                usernameOf(user),
                resolveEntry(),
                action,
                targetType == null ? "" : targetType,
                targetId == null ? "" : targetId,
                AdminOperationActions.RESULT_DENIED,
                detail
        );
    }

    public void recordFetchAction(String action, String targetType, String targetId, String operatorUsername,
                                  Map<String, Object> detail) {
        User user = lookupByUsername(operatorUsername);
        Map<String, Object> merged = requestContextDetail();
        if (detail != null) {
            merged.putAll(detail);
        }
        record(
                user == null ? (operatorUsername == null ? "" : operatorUsername) : userIdOf(user),
                operatorUsername == null ? "" : operatorUsername,
                AdminOperationActions.ENTRY_ADMIN,
                action,
                targetType,
                targetId,
                AdminOperationActions.RESULT_SUCCESS,
                merged
        );
    }

    public void recordAgentAction(User user, String action, String targetType, String targetId,
                                  String result, Map<String, Object> detail) {
        String entry = user != null && user.getUserType() != null && user.getUserType() == 1127
                ? AdminOperationActions.ENTRY_ADMIN
                : AdminOperationActions.ENTRY_USER;
        Map<String, Object> merged = requestContextDetail();
        if (detail != null) {
            merged.putAll(detail);
        }
        record(
                userIdOf(user),
                usernameOf(user),
                entry,
                action,
                targetType,
                targetId,
                result,
                merged
        );
    }

    public static String newAuditId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static String userIdOf(User user) {
        if (user == null || user.getUserId() == null) {
            return "";
        }
        return String.valueOf(user.getUserId());
    }

    public static String usernameOf(User user) {
        return user == null || user.getUsername() == null ? "" : user.getUsername();
    }

    public static String resolveEntry() {
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return AdminOperationActions.ENTRY_ADMIN;
        }
        String path = request.getRequestURI();
        if (path != null && path.startsWith("/admin/console")) {
            return AdminOperationActions.ENTRY_CONSOLE;
        }
        if (path != null && path.startsWith("/api/")) {
            return AdminOperationActions.ENTRY_USER;
        }
        return AdminOperationActions.ENTRY_ADMIN;
    }

    public static boolean isConsoleEntry() {
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return false;
        }
        String path = request.getRequestURI();
        return path != null && path.startsWith("/admin/console");
    }

    private User lookupByUsername(String username) {
        if (username == null || username.isBlank()) {
            return null;
        }
        List<User> users = userDao.getUserByUsername(username);
        if (users == null || users.isEmpty()) {
            return null;
        }
        return users.get(0);
    }

    private Map<String, Object> requestContextDetail() {
        Map<String, Object> detail = new LinkedHashMap<>();
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return detail;
        }
        String method = request.getMethod();
        String path = request.getRequestURI();
        if (method != null && !method.isBlank()) {
            detail.put("httpMethod", method);
        }
        if (path != null && !path.isBlank()) {
            detail.put("requestPath", path);
        }
        return detail;
    }

    private String serializeDetail(Map<String, Object> detail) {
        Map<String, Object> sanitized = sanitize(detail);
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(sanitized);
            if (bytes.length <= AdminOperationActions.DETAIL_JSON_MAX_BYTES) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
            sanitized.put("truncated", true);
            byte[] truncated = objectMapper.writeValueAsBytes(sanitized);
            if (truncated.length <= AdminOperationActions.DETAIL_JSON_MAX_BYTES) {
                return new String(truncated, StandardCharsets.UTF_8);
            }
            return "{\"truncated\":true}";
        } catch (Exception e) {
            log.warn("序列化审计 detail_json 失败，写入空对象：{}", e.getMessage());
            return "{}";
        }
    }

    private Map<String, Object> sanitize(Map<String, Object> detail) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        if (detail == null) {
            return sanitized;
        }
        for (Map.Entry<String, Object> entry : detail.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            if (isSensitive(entry.getKey())) {
                continue;
            }
            sanitized.put(entry.getKey(), entry.getValue());
        }
        return sanitized;
    }

    private boolean isSensitive(String key) {
        String lower = key.toLowerCase();
        for (String sensitive : SENSITIVE_KEYS) {
            if (lower.contains(sensitive.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletAttributes) {
            return servletAttributes.getRequest();
        }
        return null;
    }
}
