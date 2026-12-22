package world.willfrog.agent.platform.entity;

/**
 * 模型调用成本行的计费状态。一次调用只取一个主状态，判定顺序见
 * {@link world.willfrog.agent.platform.service.AgentRunLlmCallCostRecorder}。
 */
public final class AgentLlmCallBillingStatus {

    public static final String OK = "OK";
    public static final String UNPRICED = "UNPRICED";
    public static final String TOKENS_MISSING = "TOKENS_MISSING";
    public static final String PROVIDER_ERROR = "PROVIDER_ERROR";
    public static final String TIMEOUT = "TIMEOUT";

    private AgentLlmCallBillingStatus() {
    }
}
