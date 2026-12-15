package world.willfrog.agent.platform.capability;

/**
 * 创建任务时来源选择不合法（来源不存在、暂不可用或开启能力却传了空来源数组）。
 * 网关把它映射成真实 HTTP 400，错误码 {@code AGENT_SOURCE_INVALID}。
 */
public class AgentSourceInvalidException extends RuntimeException {

    public static final String ERROR_CODE = "AGENT_SOURCE_INVALID";

    public AgentSourceInvalidException(String message) {
        super(message);
    }
}
