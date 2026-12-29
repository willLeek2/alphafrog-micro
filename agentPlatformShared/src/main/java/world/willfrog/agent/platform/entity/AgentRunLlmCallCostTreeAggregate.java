package world.willfrog.agent.platform.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/**
 * 根运行范围（根运行及其子运行）的模型调用成本聚合结果，对应
 * {@code AgentRunLlmCallCostMapper.sumCostByRunTree} 的一行。
 *
 * <p>没有计费行时数据库返回全零；调用方按 {@code turns == 0} 区分「没有数据」与「费用为零」。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunLlmCallCostTreeAggregate {

    /** 输入词元合计。 */
    private Long inputTokens;

    /** 输出词元合计。 */
    private Long outputTokens;

    /** 缓存命中词元合计。 */
    private Long cachedTokens;

    /** 标准单价费用合计；未定价与词元缺失行按 0 计入。 */
    private BigDecimal costAmount;

    /** 服务商实际费用合计。 */
    private BigDecimal providerActualCost;

    /** 服务商缓存折扣合计。 */
    private BigDecimal providerCacheDiscount;

    /** 模型调用记录行数，包含失败调用与异常计费行。 */
    private Long turns;

    /** 异常计费行数（{@code billing_status != 'OK'}）。 */
    private Long abnormalBillingCount;

    /** 模型调用失败次数（{@code billing_status} 为 {@code PROVIDER_ERROR} 或 {@code TIMEOUT}）。 */
    private Long llmCallFailureCount;
}
