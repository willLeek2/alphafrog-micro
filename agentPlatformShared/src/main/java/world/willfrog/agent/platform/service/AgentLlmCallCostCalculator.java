package world.willfrog.agent.platform.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 模型调用主成本计算公式。单位 {@code PER_MILLION_TOKENS}，按「缓存词元含在输入词元内」计算。
 *
 * <p>词元先转成 {@link BigDecimal}，再除以 1000000，除法中间精度 16 位、{@link RoundingMode#HALF_UP}；
 * 三项相加后写入前统一 {@code setScale(8, HALF_UP)}。单价快照按表内已有 8 位小数参与计算，不再二次舍入。</p>
 */
final class AgentLlmCallCostCalculator {

    static final BigDecimal MILLION = new BigDecimal("1000000");
    static final int DIVISION_SCALE = 16;
    static final int STORE_SCALE = 8;
    static final RoundingMode ROUNDING = RoundingMode.HALF_UP;
    static final String COST_SOURCE_PRICE_TABLE = "PRICE_TABLE";

    private AgentLlmCallCostCalculator() {
    }

    /**
     * @param inputTokens        输入词元，已通过非负校验
     * @param outputTokens       输出词元，已通过非负校验
     * @param cachedTokens       参与计算的缓存词元（已按输入词元上限截断；空或 0 时按 0）
     * @param inputUnitPrice     输入单价，非空
     * @param outputUnitPrice    输出单价，非空
     * @param cachedUnitPrice    缓存单价；缓存词元为 0 时不使用
     */
    static BigDecimal calculate(long inputTokens,
                                long outputTokens,
                                long cachedTokens,
                                BigDecimal inputUnitPrice,
                                BigDecimal outputUnitPrice,
                                BigDecimal cachedUnitPrice) {
        long cached = Math.max(0L, cachedTokens);
        long uncached = inputTokens - cached;
        BigDecimal cachedPrice = cachedUnitPrice == null ? inputUnitPrice : cachedUnitPrice;
        BigDecimal inputPart = millionths(uncached).multiply(inputUnitPrice);
        BigDecimal cachedPart = millionths(cached).multiply(cachedPrice);
        BigDecimal outputPart = millionths(outputTokens).multiply(outputUnitPrice);
        return inputPart.add(cachedPart).add(outputPart).setScale(STORE_SCALE, ROUNDING);
    }

    static BigDecimal millionths(long tokens) {
        return BigDecimal.valueOf(tokens).divide(MILLION, DIVISION_SCALE, ROUNDING);
    }
}
