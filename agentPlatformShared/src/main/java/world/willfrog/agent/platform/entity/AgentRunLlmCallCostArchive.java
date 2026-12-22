package world.willfrog.agent.platform.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 模型调用成本归档行，对应表 {@code alphafrog_agent_run_llm_call_cost_archive}。
 *
 * <p>列与成本表相同，并额外保存 {@code archivedAt}。归档插入保留原 {@code id} 与 {@code recordId}。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunLlmCallCostArchive {

    private Long id;
    private String recordId;
    private String runId;
    private String userId;
    private String traceId;
    private String requestId;
    private String endpointName;
    private String modelName;
    private String phase;
    private String todoId;
    private Long inputTokens;
    private Long outputTokens;
    private Long cachedTokens;
    private String priceVersion;
    private String priceUnit;
    private BigDecimal inputUnitPrice;
    private BigDecimal outputUnitPrice;
    private BigDecimal cachedInputUnitPrice;
    private BigDecimal providerActualCost;
    private BigDecimal providerUpstreamCost;
    private BigDecimal providerCacheDiscount;
    private Boolean byok;
    private BigDecimal costAmount;
    private String costSource;
    private String billingStatus;
    private String currency;
    private OffsetDateTime calledAt;
    private Integer attemptCount;
    private String errorMessage;
    private OffsetDateTime createdAt;
    private String ext;
    /** 归档写入时间。 */
    private OffsetDateTime archivedAt;
}
