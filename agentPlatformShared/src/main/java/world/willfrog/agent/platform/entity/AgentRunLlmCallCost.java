package world.willfrog.agent.platform.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 逻辑模型调用成本明细，对应表 {@code alphafrog_agent_run_llm_call_cost}。
 *
 * <p>一次逻辑调用一行。幂等身份是 {@code (runId, traceId)}：重复到达只保留第一条。
 * 请求编号作为可空次级唯一键。本表不设指向运行表的外键；运行删除后成本行保留到清理任务处理。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunLlmCallCost {

    /** 主键；插入后由数据库回填。 */
    private Long id;

    /** 写入接口返回的稳定业务编号，UUID 去掉横线。 */
    private String recordId;

    /** 运行编号，与 {@code alphafrog_agent_run.id} 同宽。 */
    private String runId;

    /** 从运行表取得的用户编号。 */
    private String userId;

    /** 调用编号，与逻辑调用 {@code llmTraceId} 一致。 */
    private String traceId;

    /** 服务商请求编号；空字符串按没有编号处理。 */
    private String requestId;

    /** 入口名。 */
    private String endpointName;

    /** 实际模型名。 */
    private String modelName;

    /** 运行阶段。 */
    private String phase;

    /** 与轨迹对应的待办编号。 */
    private String todoId;

    /** 输入词元；未取到为空，0 表示计数为零。 */
    private Long inputTokens;

    /** 输出词元；未取到为空，0 表示计数为零。 */
    private Long outputTokens;

    /** 缓存命中词元。 */
    private Long cachedTokens;

    /** 计价时使用的单价版本；未定价为空。 */
    private String priceVersion;

    /** 有价时为 {@code PER_MILLION_TOKENS}。 */
    private String priceUnit;

    /** 计算时输入单价快照。 */
    private BigDecimal inputUnitPrice;

    /** 计算时输出单价快照。 */
    private BigDecimal outputUnitPrice;

    /** 计算时缓存输入单价快照。 */
    private BigDecimal cachedInputUnitPrice;

    /** 服务商实际费用，供对账使用。 */
    private BigDecimal providerActualCost;

    /** 服务商上游费用。 */
    private BigDecimal providerUpstreamCost;

    /** 服务商缓存折扣。 */
    private BigDecimal providerCacheDiscount;

    /** 是否使用调用方自带密钥。 */
    private Boolean byok;

    /** 主成本；未定价、词元缺失、失败或超时时为空。 */
    private BigDecimal costAmount;

    /** 有金额时为 {@code PRICE_TABLE}。 */
    private String costSource;

    /** 计费状态，取值见 {@link AgentLlmCallBillingStatus}。 */
    private String billingStatus;

    /** 币种，默认 USD。 */
    private String currency;

    /** 调用完成时间；匹配单价和清理扫描使用本列。 */
    private OffsetDateTime calledAt;

    /** 逻辑调用内 HTTP 尝试次数，至少为 1。 */
    private Integer attemptCount;

    /** 失败摘要，最长 1000 字符。 */
    private String errorMessage;

    /** 入库时间；为空时由数据库当前时间填充。 */
    private OffsetDateTime createdAt;

    /** 附加字段 JSON，例如 {@code durationMs}。 */
    private String ext;
}
