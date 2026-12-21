package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 回测冻结输入。字段与入库紧凑 JSON 对应。
 */
public record FrozenInput(
        FrozenCosts costs,
        String dataCutoffDate,
        String dataSnapshotId,
        OffsetDateTime decisionTime,
        BigDecimal initialCash,
        String ledgerCutoff,
        String priceChoice,
        FrozenRange range,
        List<FrozenRuleVersion> ruleVersions,
        String silo,
        List<FrozenTarget> targets,
        String timezone
) {
    public record FrozenCosts(
            BigDecimal ashareLotSize,
            BigDecimal ashareLotStep,
            Map<String, BigDecimal> feeAmountBySymbol,
            Map<String, BigDecimal> feeBySymbol,
            BigDecimal slippage,
            BigDecimal starLotSize,
            BigDecimal starLotStep,
            BigDecimal taxRate,
            BigDecimal ashareLimitPct,
            BigDecimal starLimitPct
    ) {
    }

    public record FrozenRange(String fromDate, String toDate) {
    }

    public record FrozenRuleVersion(int rank, String ruleId, String version) {
    }

    public record FrozenTarget(String symbol, String symbolType, BigDecimal weight) {
    }
}
