package world.willfrog.agent.platform.backtest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * 规则分仓回测场景识别与固定文件名。
 *
 * <p>场景键写在运行扩展字段 {@code ext.context_json} 顶层：{@code scenario} 为
 * {@code portfolio_rule_backtest}。本类只做读取，不改提示词或工具名单。</p>
 */
public final class BacktestSceneSupport {

    public static final String SCENARIO_PORTFOLIO_RULE_BACKTEST = "portfolio_rule_backtest";
    public static final String CONTEXT_JSON_KEY = "context_json";
    public static final String EXT_INITIAL_DATASET_KEY = "backtest_initial_dataset";

    public static final String INITIAL_STATE_FILE = "00_backtest_initial_state.json";
    public static final String INITIAL_STATE_META_FILE = "00_backtest_initial_state.meta.json";
    public static final String INITIAL_STATE_ORIGINAL_ID = "00_backtest_initial_state";

    public static final String SUMMARY_FILE = "规则分仓回测汇总.json";
    public static final String TRADES_FILE = "规则分仓完整交易记录.json";
    public static final String REJECTION_FILE = "规则分仓回测违规回执.json";

    public static final String LEDGER_DIGEST_CONSTANT = "AF_BACKTEST_LEDGER_V1";
    public static final String REJECT_DIGEST_CONSTANT = "AF_BACKTEST_LEDGER_V1_REJECT";
    public static final String LOT_REJECT_MESSAGE = "给定的回测策略不符合实际交易手数规则，无法执行";
    public static final String REJECT_STATUS = "REJECTED_LOT_SIZE_RULE";

    public static final String DEFAULT_PRICE_MODE = "hl_avg";
    public static final String SCHEMA_VERSION = "1";
    public static final String DATASET_FORMAT = "json";

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private BacktestSceneSupport() {
    }

    public static boolean isPortfolioRuleBacktest(String extJson, ObjectMapper objectMapper) {
        return SCENARIO_PORTFOLIO_RULE_BACKTEST.equals(readScenario(extJson, objectMapper));
    }

    public static String readScenario(String extJson, ObjectMapper objectMapper) {
        Object scenario = readContextMap(extJson, objectMapper).get("scenario");
        return scenario == null ? "" : String.valueOf(scenario);
    }

    public static Map<String, Object> readContextMap(String extJson, ObjectMapper objectMapper) {
        JsonNode ext = parseObject(extJson, objectMapper);
        if (ext == null) {
            return Map.of();
        }
        JsonNode context = ext.get(CONTEXT_JSON_KEY);
        if (context == null || context.isNull()) {
            return Map.of();
        }
        if (context.isTextual()) {
            return parseMap(context.textValue(), objectMapper);
        }
        if (context.isObject()) {
            Map<String, Object> map = objectMapper.convertValue(context, MAP_TYPE);
            return map == null ? Map.of() : map;
        }
        return Map.of();
    }

    public static JsonNode parseObject(String json, ObjectMapper objectMapper) {
        if (json == null || json.isBlank() || objectMapper == null) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    static Map<String, Object> parseMap(String json, ObjectMapper objectMapper) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            if (node == null || !node.isObject()) {
                return Map.of();
            }
            Map<String, Object> map = objectMapper.convertValue(node, MAP_TYPE);
            return map == null ? Map.of() : map;
        } catch (Exception ignored) {
            return Map.of();
        }
    }
}
