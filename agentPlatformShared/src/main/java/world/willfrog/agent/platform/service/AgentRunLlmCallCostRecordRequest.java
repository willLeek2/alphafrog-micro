package world.willfrog.agent.platform.service;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 一次逻辑模型调用结束时交给 {@link AgentRunLlmCallCostRecorder#record} 的写入参数。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunLlmCallCostRecordRequest {

    /** 运行编号；为空时记录器从 {@code AgentContext.getRunId()} 读取。 */
    private String runId;
    /** 逻辑调用编号，与观测用的基础 {@code llmTraceId} 一致。 */
    private String traceId;
    /** 服务商请求编号；空字符串按没有编号处理。 */
    private String requestId;
    private String endpointName;
    private String modelName;
    private String phase;
    private String todoId;
    private Long inputTokens;
    private Long outputTokens;
    private Long cachedTokens;
    private BigDecimal providerActualCost;
    private BigDecimal providerUpstreamCost;
    private BigDecimal providerCacheDiscount;
    private Boolean byok;
    /** 调用完成时间；为空时使用记录器调用时刻。 */
    private OffsetDateTime calledAt;
    /** HTTP 尝试次数；空或小于 1 时记为 1。 */
    private Integer attemptCount;
    private String errorMessage;
    private Long durationMs;
    /** 用于沿 cause 链识别超时的异常；可为空。 */
    private Throwable error;
    /** {@code attempts()} 每条记录的错误摘要，供超时文本识别。 */
    @Builder.Default
    private List<String> attemptErrors = new ArrayList<>();
    /** 非超时的服务商失败。超时判定优先于本标记。 */
    private boolean providerFailed;
}
