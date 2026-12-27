package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 用组合指标字符串值判断 0 到 3 条条件。空字符串或缺失视为指标不可用，不当成 0。
 */
public final class DisciplineConditionEval {
    public enum Result {
        TRUE,
        FALSE,
        UNAVAILABLE
    }

    private static final Map<String, String> FIELD_TO_METRIC = Map.of(
            CandidateIndicatorCatalog.RETURN_PCT, "returnPct",
            CandidateIndicatorCatalog.VOLATILITY, "volatility",
            CandidateIndicatorCatalog.MAX_DRAWDOWN, "maxDrawdown",
            CandidateIndicatorCatalog.CASH_RATIO, "cashRatio",
            CandidateIndicatorCatalog.POSITION_RATIO, "positionRatio",
            CandidateIndicatorCatalog.DAYS_SINCE_LAST_REBALANCE, "daysSinceLastRebalance"
    );

    private DisciplineConditionEval() {
    }

    public static Result evaluate(DisciplineRuleJson rule, Map<String, String> metrics) {
        if (rule == null) {
            return Result.TRUE;
        }
        return evaluate(rule.conditions(), rule.conditionJoin(), metrics);
    }

    public static Result evaluate(List<DisciplineRuleJson.Condition> conditions,
                                  DisciplineRuleJson.ConditionJoin join,
                                  Map<String, String> metrics) {
        if (conditions == null || conditions.isEmpty()) {
            return Result.TRUE;
        }
        boolean anyTrue = false;
        boolean anyFalse = false;
        for (DisciplineRuleJson.Condition condition : conditions) {
            Result item = evaluateOne(condition, metrics);
            if (item == Result.UNAVAILABLE) {
                return Result.UNAVAILABLE;
            }
            if (item == Result.TRUE) {
                anyTrue = true;
            } else {
                anyFalse = true;
            }
        }
        if (join == DisciplineRuleJson.ConditionJoin.ANY) {
            return anyTrue ? Result.TRUE : Result.FALSE;
        }
        return anyFalse ? Result.FALSE : Result.TRUE;
    }

    private static Result evaluateOne(DisciplineRuleJson.Condition condition, Map<String, String> metrics) {
        if (condition == null) {
            return Result.UNAVAILABLE;
        }
        BigDecimal actual = readMetric(condition.indicator(), metrics);
        if (actual == null || condition.value() == null || condition.operator() == null) {
            return Result.UNAVAILABLE;
        }
        int cmp = actual.compareTo(condition.value());
        boolean matched = switch (condition.operator()) {
            case ">" -> cmp > 0;
            case ">=" -> cmp >= 0;
            case "<" -> cmp < 0;
            case "<=" -> cmp <= 0;
            default -> false;
        };
        return matched ? Result.TRUE : Result.FALSE;
    }

    private static BigDecimal readMetric(String indicator, Map<String, String> metrics) {
        if (metrics == null) {
            return null;
        }
        String camel = FIELD_TO_METRIC.get(indicator);
        String raw = firstPresent(metrics.get(indicator), camel == null ? null : metrics.get(camel));
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String firstPresent(String first, String second) {
        if (first != null) {
            return first;
        }
        return second;
    }
}
