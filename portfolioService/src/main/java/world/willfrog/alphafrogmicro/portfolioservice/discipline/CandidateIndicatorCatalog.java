package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纪律规则条件可选的平台候选指标。清单给规则编辑页；检查时按字段名到组合指标取值。
 */
@Component
public class CandidateIndicatorCatalog {
    public static final String RETURN_PCT = "return_pct";
    public static final String VOLATILITY = "volatility";
    public static final String MAX_DRAWDOWN = "max_drawdown";
    public static final String POSITION_RATIO = "position_ratio";
    public static final String DAYS_SINCE_LAST_REBALANCE = "days_since_last_rebalance";
    public static final String CASH_RATIO = "cash_ratio";

    private static final List<Indicator> INDICATORS = List.of(
            new Indicator("涨跌幅", RETURN_PCT, 20),
            new Indicator("日波动率", VOLATILITY, 60),
            new Indicator("组合最大回撤", MAX_DRAWDOWN, 20),
            new Indicator("当前持仓占比", POSITION_RATIO, null),
            new Indicator("距离上次调仓的天数", DAYS_SINCE_LAST_REBALANCE, null),
            new Indicator("现金比例", CASH_RATIO, null)
    );
    private static final Map<String, Indicator> BY_FIELD;

    static {
        Map<String, Indicator> index = new LinkedHashMap<>();
        for (Indicator indicator : INDICATORS) {
            index.put(indicator.field(), indicator);
        }
        BY_FIELD = Collections.unmodifiableMap(index);
    }

    public List<Indicator> list() {
        return INDICATORS;
    }

    public boolean contains(String field) {
        return field != null && BY_FIELD.containsKey(field);
    }

    public record Indicator(String name, String field, Integer defaultWindow) {
    }
}
