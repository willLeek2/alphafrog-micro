package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class DefaultMetricCalculationService implements MetricCalculationService {

    public static final String NOTE =
            "最大回撤按每日收盘或净值相对历史峰值计算，有局限。本步尚未接入含现金的每日总资产。";
    public static final String REASON_CASH_AND_HISTORY = "依赖组合 01 现金账本与历史估值尚未就绪";
    public static final String REASON_LEDGER = "依赖组合 01 账本尚未就绪";
    public static final String REASON_REBALANCE = "依赖组合 01/02 调仓记录尚未就绪";

    @Override
    public MetricsResponse firstStepPortfolioMetrics(LocalDate from, LocalDate to) {
        Map<String, String> fieldReasons = new LinkedHashMap<>();
        fieldReasons.put("return_pct", REASON_CASH_AND_HISTORY);
        fieldReasons.put("volatility", REASON_CASH_AND_HISTORY);
        fieldReasons.put("max_drawdown", REASON_CASH_AND_HISTORY);
        fieldReasons.put("cash_ratio", REASON_LEDGER);
        fieldReasons.put("position_ratio", REASON_LEDGER);
        fieldReasons.put("days_since_last_rebalance", REASON_REBALANCE);
        return MetricsResponse.builder()
                .returnPct("")
                .volatility("")
                .maxDrawdown("")
                .cashRatio("")
                .positionRatio("")
                .daysSinceLastRebalance("")
                .fromDate(from.toString())
                .toDate(to.toString())
                .note(NOTE)
                .fieldReasons(fieldReasons)
                .build();
    }
}
