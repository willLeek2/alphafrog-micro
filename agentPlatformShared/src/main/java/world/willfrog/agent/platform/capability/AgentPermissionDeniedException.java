package world.willfrog.agent.platform.capability;

import java.util.List;

/**
 * 当前业务角色无权使用调试参数、未授权来源或管理员专用查询参数。
 * 网关把它映射成 HTTP 403，错误码 {@code AGENT_PERMISSION_DENIED}。
 */
public class AgentPermissionDeniedException extends RuntimeException {

    public static final String ERROR_CODE = "AGENT_PERMISSION_DENIED";

    private final List<String> deniedFields;
    private final String roleKey;

    public AgentPermissionDeniedException(String message, List<String> deniedFields, String roleKey) {
        super(message);
        this.deniedFields = deniedFields == null ? List.of() : List.copyOf(deniedFields);
        this.roleKey = roleKey == null ? "" : roleKey;
    }

    public List<String> deniedFields() {
        return deniedFields;
    }

    public String roleKey() {
        return roleKey;
    }
}
