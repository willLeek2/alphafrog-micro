package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 主成本公式：百万分之一词元 × 单价，中间 16 位 HALF_UP，写入 8 位 HALF_UP。
 */
class AgentLlmCallCostCalculatorTest {

    @Test
    void oneMillionInputTokensAtUnitPriceOneEqualsOne() {
        BigDecimal cost = AgentLlmCallCostCalculator.calculate(
                1_000_000L, 0L, 0L,
                new BigDecimal("1.00000000"),
                new BigDecimal("2.00000000"),
                new BigDecimal("0.50000000"));
        assertThat(cost).isEqualByComparingTo("1.00000000");
        assertThat(cost.scale()).isEqualTo(8);
    }

    @Test
    void cachedTokensInsideInputUseCachedPriceForCachedPortion() {
        // (1000 - 200) / 1e6 * 1 + 200 / 1e6 * 0.5 + 400 / 1e6 * 2
        BigDecimal cost = AgentLlmCallCostCalculator.calculate(
                1000L, 400L, 200L,
                new BigDecimal("1.00000000"),
                new BigDecimal("2.00000000"),
                new BigDecimal("0.50000000"));
        BigDecimal expected = millionths(800).multiply(new BigDecimal("1.00000000"))
                .add(millionths(200).multiply(new BigDecimal("0.50000000")))
                .add(millionths(400).multiply(new BigDecimal("2.00000000")))
                .setScale(8, RoundingMode.HALF_UP);
        assertThat(cost).isEqualByComparingTo(expected);
        assertThat(cost.scale()).isEqualTo(8);
    }

    @Test
    void zeroCachedUsesInputPriceForAllInputTokens() {
        BigDecimal cost = AgentLlmCallCostCalculator.calculate(
                3L, 1L, 0L,
                new BigDecimal("1.23456789"),
                new BigDecimal("2.00000000"),
                null);
        BigDecimal expected = millionths(3).multiply(new BigDecimal("1.23456789"))
                .add(millionths(0).multiply(new BigDecimal("1.23456789")))
                .add(millionths(1).multiply(new BigDecimal("2.00000000")))
                .setScale(8, RoundingMode.HALF_UP);
        assertThat(cost).isEqualByComparingTo(expected);
    }

    @Test
    void halfUpRoundsToEightDecimalPlaces() {
        // 1 / 1e6 * 1.23456785 = 0.00000123456785 → 8 位 HALF_UP = 0.00000123
        BigDecimal cost = AgentLlmCallCostCalculator.calculate(
                1L, 0L, 0L,
                new BigDecimal("1.23456785"),
                BigDecimal.ZERO,
                null);
        assertThat(cost).isEqualByComparingTo("0.00000123");
        assertThat(cost.scale()).isEqualTo(8);
    }

    @Test
    void identicalInputsProduceIdenticalEightDecimalResults() {
        BigDecimal first = AgentLlmCallCostCalculator.calculate(
                12345L, 6789L, 111L,
                new BigDecimal("0.14000000"),
                new BigDecimal("0.28000000"),
                new BigDecimal("0.03500000"));
        BigDecimal second = AgentLlmCallCostCalculator.calculate(
                12345L, 6789L, 111L,
                new BigDecimal("0.14000000"),
                new BigDecimal("0.28000000"),
                new BigDecimal("0.03500000"));
        assertThat(first).isEqualByComparingTo(second);
        assertThat(first.scale()).isEqualTo(8);
    }

    private static BigDecimal millionths(long tokens) {
        return BigDecimal.valueOf(tokens).divide(
                AgentLlmCallCostCalculator.MILLION,
                AgentLlmCallCostCalculator.DIVISION_SCALE,
                AgentLlmCallCostCalculator.ROUNDING);
    }
}
