package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 严格回测成功时带回的净值和执行元数据。占位引擎不会返回成功结果。
 */
public record StrictBacktestResult(
        List<DailyNav> navSeries,
        String engineVersion,
        String dataSnapshotId,
        OffsetDateTime dataCutoffAt,
        String resultHash
) {
    public StrictBacktestResult {
        navSeries = navSeries == null ? List.of() : List.copyOf(navSeries);
        engineVersion = engineVersion == null ? "" : engineVersion;
        dataSnapshotId = dataSnapshotId == null ? "" : dataSnapshotId;
        resultHash = resultHash == null ? "" : resultHash;
    }

    public static StrictBacktestResult empty() {
        return new StrictBacktestResult(List.of(), "", "", null, "");
    }

    public record DailyNav(
            LocalDate tradeDate,
            BigDecimal nav,
            BigDecimal returnPct,
            BigDecimal benchmarkNav,
            BigDecimal drawdown
    ) {
    }
}
