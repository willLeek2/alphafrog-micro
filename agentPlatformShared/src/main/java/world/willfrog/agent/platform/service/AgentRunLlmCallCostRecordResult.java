package world.willfrog.agent.platform.service;

import java.math.BigDecimal;

/**
 * {@link AgentRunLlmCallCostRecorder#record} 的返回值。
 *
 * @param recordId     成本行业务编号；跳过写入或请求编号冲突时为空
 * @param priceVersion 计价使用的单价版本
 * @param costAmount   主成本
 * @param currency     币种
 * @param existingHit  是否命中已有 {@code (run_id, trace_id)} 行
 * @param billingStatus 计费状态；跳过写入时为空
 * @param written      是否新插入了一行
 */
public record AgentRunLlmCallCostRecordResult(String recordId,
                                              String priceVersion,
                                              BigDecimal costAmount,
                                              String currency,
                                              boolean existingHit,
                                              String billingStatus,
                                              boolean written) {

    static AgentRunLlmCallCostRecordResult skipped() {
        return new AgentRunLlmCallCostRecordResult(null, null, null, null, false, null, false);
    }
}
