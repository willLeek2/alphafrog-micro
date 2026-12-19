package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DefaultMetricCalculationServiceTest {

    private final DefaultMetricCalculationService service = new DefaultMetricCalculationService();

    @Test
    void firstStepReturnsEmptyValuesAndPerFieldReasons() {
        MetricsResponse response = service.firstStepPortfolioMetrics(
                LocalDate.parse("2026-01-05"), LocalDate.parse("2026-09-28"));

        assertEquals("", response.getReturnPct());
        assertEquals("", response.getVolatility());
        assertEquals("", response.getMaxDrawdown());
        assertEquals("", response.getCashRatio());
        assertEquals("", response.getPositionRatio());
        assertEquals("", response.getDaysSinceLastRebalance());
        assertEquals("2026-01-05", response.getFromDate());
        assertEquals("2026-09-28", response.getToDate());
        assertEquals(DefaultMetricCalculationService.NOTE, response.getNote());
        assertEquals(
                List.of(
                        "return_pct",
                        "volatility",
                        "max_drawdown",
                        "cash_ratio",
                        "position_ratio",
                        "days_since_last_rebalance"),
                List.copyOf(response.getFieldReasons().keySet()));
        assertEquals(
                DefaultMetricCalculationService.REASON_CASH_AND_HISTORY,
                response.getFieldReasons().get("return_pct"));
        assertEquals(
                DefaultMetricCalculationService.REASON_CASH_AND_HISTORY,
                response.getFieldReasons().get("volatility"));
        assertEquals(
                DefaultMetricCalculationService.REASON_CASH_AND_HISTORY,
                response.getFieldReasons().get("max_drawdown"));
        assertEquals(
                DefaultMetricCalculationService.REASON_LEDGER,
                response.getFieldReasons().get("cash_ratio"));
        assertEquals(
                DefaultMetricCalculationService.REASON_LEDGER,
                response.getFieldReasons().get("position_ratio"));
        assertEquals(
                DefaultMetricCalculationService.REASON_REBALANCE,
                response.getFieldReasons().get("days_since_last_rebalance"));
    }
}
