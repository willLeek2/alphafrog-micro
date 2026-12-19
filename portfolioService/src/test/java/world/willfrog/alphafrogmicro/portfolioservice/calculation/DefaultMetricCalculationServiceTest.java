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
        assertEquals(
                "最大回撤按每日收盘或净值相对历史峰值计算，有局限。本步尚未接入含现金的每日总资产。",
                response.getNote());
        assertEquals(
                List.of(
                        "return_pct",
                        "volatility",
                        "max_drawdown",
                        "cash_ratio",
                        "position_ratio",
                        "days_since_last_rebalance"),
                List.copyOf(response.getFieldReasons().keySet()));
        assertEquals("依赖组合 01 现金账本与历史估值尚未就绪", response.getFieldReasons().get("return_pct"));
        assertEquals("依赖组合 01 现金账本与历史估值尚未就绪", response.getFieldReasons().get("volatility"));
        assertEquals("依赖组合 01 现金账本与历史估值尚未就绪", response.getFieldReasons().get("max_drawdown"));
        assertEquals("依赖组合 01 账本尚未就绪", response.getFieldReasons().get("cash_ratio"));
        assertEquals("依赖组合 01 账本尚未就绪", response.getFieldReasons().get("position_ratio"));
        assertEquals("依赖组合 01/02 调仓记录尚未就绪", response.getFieldReasons().get("days_since_last_rebalance"));
    }
}
