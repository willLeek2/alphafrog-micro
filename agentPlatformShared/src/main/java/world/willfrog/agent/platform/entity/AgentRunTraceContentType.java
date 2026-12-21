package world.willfrog.agent.platform.entity;

/**
 * 运行轨迹长期明细的内容类型。
 *
 * <p>英文短码直接作为 {@code alphafrog_agent_run_trace_detail.content_type} 列的取值，
 * 与迁移脚本里的 CHECK 约束一一对应，不存中文名称。中文含义只出现在文档与日志说明里。</p>
 */
public enum AgentRunTraceContentType {
    /** 提示词：请求消息列表的 JSON 文本。 */
    PROMPT,
    /** 思维链：纯文本完整推理内容。 */
    REASONING,
    /** 模型输出：纯文本完整模型输出正文。 */
    MODEL_OUTPUT,
    /** 工具参数：同步或异步工具调用参数的 JSON 文本。 */
    TOOL_PARAMS,
    /** 工具输出：工具结果文本，失败时为错误文本。 */
    TOOL_OUTPUT,
    /** 原始请求响应：脱敏后的请求与响应 JSON 文本。 */
    RAW_HTTP;

    /** 数据库存储值，即枚举名本身。 */
    public String code() {
        return name();
    }

    /**
     * 按数据库英文短码解析；未知取值抛出 {@link IllegalArgumentException}，避免静默落错类型。
     */
    public static AgentRunTraceContentType fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("contentType 不能为空");
        }
        for (AgentRunTraceContentType value : values()) {
            if (value.name().equals(code)) {
                return value;
            }
        }
        throw new IllegalArgumentException("未知的 content_type：" + code);
    }
}
