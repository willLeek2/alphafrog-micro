package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;
import java.util.List;

/**
 * 严格回测成功时带回的净值序列。占位引擎不会返回成功结果。
 */
public record StrictBacktestResult(List<BigDecimal> navSeries) {
    public StrictBacktestResult {
        navSeries = navSeries == null ? List.of() : List.copyOf(navSeries);
    }

    public static StrictBacktestResult empty() {
        return new StrictBacktestResult(List.of());
    }
}
