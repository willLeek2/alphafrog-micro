package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.QuoteRules;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 纪律规则 {@code rule_json} 的结构化解析。旧策略可能是空对象或任意文本，用 {@link #isStructured} 区分。
 * 两套目标比例不在 JSON 里，由调用方另行校验合计。
 */
public record DisciplineRuleJson(
        TriggerMode triggerMode,
        Calendar calendar,
        DeviationType deviationType,
        BigDecimal deviationThreshold,
        BigDecimal minTradeAmount,
        ExecutionPrice executionPrice,
        ConditionJoin conditionJoin,
        List<Condition> conditions
) {
    public static final String MESSAGE_INDICATOR = "条件只能从平台候选指标中选择";
    public static final String MESSAGE_ONE_LAYER = "规则只支持一层条件";
    public static final String MESSAGE_TARGET_SUM = "目标比例合计必须为 100%";
    public static final String MESSAGE_FORMAT = "规则格式不正确";
    public static final String MESSAGE_UNKNOWN_FIELD = "规则内容包含不认识的字段：";
    public static final String MESSAGE_REQUIRE_NEW_BACKTEST = "该规则需按新回测接口运行";

    private static final BigDecimal TARGET_SUM = new BigDecimal("100");
    private static final BigDecimal TARGET_TOLERANCE = new BigDecimal("0.01");
    private static final int MAX_CONDITIONS = 3;
    private static final int MAX_TRADE_AMOUNT_SCALE = 6;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final CandidateIndicatorCatalog CATALOG = new CandidateIndicatorCatalog();
    private static final Set<String> ROOT_FIELDS = Set.of(
            "triggerMode", "calendar", "deviationType", "deviationThreshold",
            "minTradeAmount", "executionPrice", "conditions", "conditionJoin");
    private static final Set<String> CONDITION_FIELDS = Set.of(
            "indicator", "operator", "value", "window");

    public enum TriggerMode {
        FIXED_CALENDAR,
        DEVIATION_THRESHOLD
    }

    public enum Calendar {
        WEEKLY,
        MONTHLY,
        QUARTER_END
    }

    public enum DeviationType {
        ABSOLUTE_PERCENTAGE_POINTS,
        RELATIVE_PERCENT
    }

    public enum ExecutionPrice {
        HIGH_LOW_MID,
        OPEN,
        CLOSE,
        HIGH,
        LOW
    }

    public enum ConditionJoin {
        ALL,
        ANY
    }

    public record Condition(String indicator, String operator, BigDecimal value, Integer window) {
    }

    public static DisciplineRuleJson parse(String json) {
        return requireStructured(json);
    }

    public static Optional<DisciplineRuleJson> tryParse(String json) {
        if (!looksStructured(json)) {
            return Optional.empty();
        }
        return Optional.of(requireStructured(json));
    }

    public static boolean isStructured(String json) {
        try {
            requireStructured(json);
            return true;
        } catch (BizException ex) {
            return false;
        }
    }

    public static boolean looksStructured(String json) {
        return looksStructured(readObject(json));
    }

    public static DisciplineRuleJson requireStructured(String json) {
        JsonNode root = readObject(json);
        if (root == null || !looksStructured(root)) {
            throw formatError();
        }
        rejectUnknown(root, ROOT_FIELDS);
        TriggerMode triggerMode = readEnum(root.get("triggerMode"), TriggerMode.class);
        Calendar calendar = null;
        DeviationType deviationType = null;
        BigDecimal deviationThreshold = null;
        if (triggerMode == TriggerMode.FIXED_CALENDAR) {
            if (!hasText(root, "calendar") || hasNonNull(root, "deviationType")
                    || hasNonNull(root, "deviationThreshold")) {
                throw formatError();
            }
            calendar = readEnum(root.get("calendar"), Calendar.class);
        } else {
            if (hasNonNull(root, "calendar") || !hasText(root, "deviationType")
                    || !hasNumber(root, "deviationThreshold")) {
                throw formatError();
            }
            deviationType = readEnum(root.get("deviationType"), DeviationType.class);
            deviationThreshold = positiveNumber(root.get("deviationThreshold"));
        }
        if (!hasNumber(root, "minTradeAmount")) {
            throw formatError();
        }
        BigDecimal minTradeAmount = positiveNumber(root.get("minTradeAmount"));
        if (QuoteRules.decimalScale(minTradeAmount) > MAX_TRADE_AMOUNT_SCALE) {
            throw formatError();
        }
        ExecutionPrice executionPrice = ExecutionPrice.HIGH_LOW_MID;
        if (hasNonNull(root, "executionPrice")) {
            executionPrice = readEnum(root.get("executionPrice"), ExecutionPrice.class);
        }
        List<Condition> conditions = readConditions(root.get("conditions"));
        ConditionJoin conditionJoin = null;
        if (!conditions.isEmpty()) {
            if (!hasText(root, "conditionJoin")) {
                throw formatError();
            }
            conditionJoin = readEnum(root.get("conditionJoin"), ConditionJoin.class);
        }
        return new DisciplineRuleJson(
                triggerMode, calendar, deviationType, deviationThreshold,
                minTradeAmount, executionPrice, conditionJoin, List.copyOf(conditions));
    }

    public static void validateTargetPercents(Collection<BigDecimal> percents) {
        if (percents == null || percents.isEmpty()) {
            throw new BizException(ResponseCode.PARAM_ERROR, MESSAGE_TARGET_SUM);
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (BigDecimal percent : percents) {
            if (percent == null) {
                throw new BizException(ResponseCode.PARAM_ERROR, MESSAGE_TARGET_SUM);
            }
            sum = sum.add(percent);
        }
        if (sum.subtract(TARGET_SUM).abs().compareTo(TARGET_TOLERANCE) > 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, MESSAGE_TARGET_SUM);
        }
    }

    private static boolean looksStructured(JsonNode root) {
        if (root == null || !root.isObject()) {
            return false;
        }
        JsonNode mode = root.get("triggerMode");
        if (mode == null || !mode.isTextual()) {
            return false;
        }
        try {
            TriggerMode.valueOf(mode.asText());
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static JsonNode readObject(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            return root != null && root.isObject() ? root : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static List<Condition> readConditions(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw oneLayer();
        }
        if (node.size() > MAX_CONDITIONS) {
            throw oneLayer();
        }
        List<Condition> conditions = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || !item.isObject()) {
                throw oneLayer();
            }
            JsonNode nested = item.get("conditions");
            if (nested != null && !nested.isNull() && (nested.isArray() || nested.isObject())) {
                throw oneLayer();
            }
            rejectUnknown(item, CONDITION_FIELDS);
            conditions.add(readCondition(item));
        }
        return conditions;
    }

    private static Condition readCondition(JsonNode item) {
        JsonNode indicatorNode = item.get("indicator");
        if (indicatorNode == null || !indicatorNode.isTextual()) {
            throw formatError();
        }
        String indicator = indicatorNode.asText();
        if (!CATALOG.contains(indicator)) {
            throw new BizException(ResponseCode.PARAM_ERROR, MESSAGE_INDICATOR);
        }
        JsonNode operatorNode = item.get("operator");
        if (operatorNode == null || !operatorNode.isTextual()) {
            throw formatError();
        }
        String operator = operatorNode.asText();
        if (!">".equals(operator) && !">=".equals(operator)
                && !"<".equals(operator) && !"<=".equals(operator)) {
            throw formatError();
        }
        if (!hasNumber(item, "value")) {
            throw formatError();
        }
        BigDecimal value = item.get("value").decimalValue();
        Integer window = null;
        if (hasNonNull(item, "window")) {
            JsonNode windowNode = item.get("window");
            if (!windowNode.isIntegralNumber() || !windowNode.canConvertToInt()) {
                throw formatError();
            }
            window = windowNode.intValue();
            if (window <= 0) {
                throw formatError();
            }
        }
        return new Condition(indicator, operator, value, window);
    }

    private static <E extends Enum<E>> E readEnum(JsonNode node, Class<E> type) {
        if (node == null || !node.isTextual()) {
            throw formatError();
        }
        try {
            return Enum.valueOf(type, node.asText());
        } catch (IllegalArgumentException ex) {
            throw formatError();
        }
    }

    private static BigDecimal positiveNumber(JsonNode node) {
        if (node == null || !node.isNumber()) {
            throw formatError();
        }
        BigDecimal value = node.decimalValue();
        if (value.signum() <= 0) {
            throw formatError();
        }
        return value;
    }

    private static boolean hasText(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isTextual();
    }

    private static boolean hasNumber(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isNumber();
    }

    private static boolean hasNonNull(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && !node.isNull();
    }

    private static void rejectUnknown(JsonNode node, Set<String> allowed) {
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw new BizException(ResponseCode.PARAM_ERROR, MESSAGE_UNKNOWN_FIELD + name);
            }
        }
    }

    private static BizException formatError() {
        return new BizException(ResponseCode.PARAM_ERROR, MESSAGE_FORMAT);
    }

    private static BizException oneLayer() {
        return new BizException(ResponseCode.PARAM_ERROR, MESSAGE_ONE_LAYER);
    }
}
