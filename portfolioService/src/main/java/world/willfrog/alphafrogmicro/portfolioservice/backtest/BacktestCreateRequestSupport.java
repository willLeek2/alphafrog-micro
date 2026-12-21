package world.willfrog.alphafrogmicro.portfolioservice.backtest;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.CalculationRequestValidator;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DefaultBacktestCostSettings;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInput;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 创建回测时的决策时间、时区与成本参数解析。
 */
public final class BacktestCreateRequestSupport {
    public static final String PARAM_FORMAT = "参数格式错误";
    static final String FEE_RATE_REJECTED = "不允许多只资产共用一个费率";
    static final String LOT_REJECTED = "最小申报数量与递增步长由平台配置决定，不支持在创建回测时传入";
    static final String LIMIT_REJECTED = "涨跌停比例由平台配置决定，不支持在创建回测时传入";
    static final String TIMEZONE_REJECTED = "时区无法识别";

    private static final Set<String> PRICE_CHOICES = Set.of("MID_HL", "OPEN", "HIGH", "LOW", "CLOSE");
    private static final Set<String> ALLOWED_PARAM_KEYS = Set.of(
            "feeBySymbol", "feeAmountBySymbol", "slippage", "taxRate", "priceChoice");
    private static final Set<String> LOT_KEYS = Set.of(
            "ashareLotSize", "ashareLotStep", "starLotSize", "starLotStep");
    private static final Set<String> LIMIT_KEYS = Set.of("ashareLimitPct", "starLimitPct");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private BacktestCreateRequestSupport() {
    }

    public static OffsetDateTime parseDecisionTime(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        String trimmed = raw.trim();
        if (trimmed.indexOf('.') >= 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        try {
            return OffsetDateTime.parse(trimmed);
        } catch (DateTimeException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
    }

    public static String resolveCreateTimezone(String requestTimezone, String portfolioTimezone) {
        if (requestTimezone != null && !requestTimezone.isBlank()) {
            return requireIana(requestTimezone.trim());
        }
        if (portfolioTimezone != null && !portfolioTimezone.isBlank()) {
            return requireIana(portfolioTimezone.trim());
        }
        return PortfolioConstants.DEFAULT_TIMEZONE;
    }

    public static OffsetDateTime convertToTimezone(OffsetDateTime decisionTime, String timezone) {
        ZoneId zone = ZoneId.of(timezone);
        return decisionTime.atZoneSameInstant(zone).toOffsetDateTime().truncatedTo(ChronoUnit.SECONDS);
    }

    public static MergedCosts mergeCosts(String paramsJson, DefaultBacktestCostSettings settings) {
        JsonNode root = readObject(paramsJson);
        if (root.has("feeRate")) {
            throw new BizException(ResponseCode.PARAM_ERROR, FEE_RATE_REJECTED);
        }
        for (String key : LOT_KEYS) {
            if (root.has(key)) {
                throw new BizException(ResponseCode.PARAM_ERROR, LOT_REJECTED);
            }
        }
        for (String key : LIMIT_KEYS) {
            if (root.has(key)) {
                throw new BizException(ResponseCode.PARAM_ERROR, LIMIT_REJECTED);
            }
        }
        Iterator<String> names = root.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!ALLOWED_PARAM_KEYS.contains(key)) {
                throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
            }
        }

        Map<String, BigDecimal> feeBySymbol = readDecimalMap(root.get("feeBySymbol"), false);
        Map<String, BigDecimal> feeAmountBySymbol = readDecimalMap(root.get("feeAmountBySymbol"), true);
        BigDecimal slippage = optionalRate(root, "slippage", settings.getSlippage());
        BigDecimal taxRate = optionalRate(root, "taxRate", settings.getTaxRate());
        String priceChoice = optionalPriceChoice(root, settings.getPriceChoice());

        FrozenInput.FrozenCosts costs = new FrozenInput.FrozenCosts(
                new BigDecimal(settings.getAshareLotSize()),
                new BigDecimal(settings.getAshareLotStep()),
                feeAmountBySymbol,
                feeBySymbol,
                slippage,
                new BigDecimal(settings.getStarLotSize()),
                new BigDecimal(settings.getStarLotStep()),
                taxRate,
                new BigDecimal(settings.getAshareLimitPct()),
                new BigDecimal(settings.getStarLimitPct())
        );
        return new MergedCosts(costs, priceChoice);
    }

    private static String requireIana(String timezone) {
        if (!CalculationRequestValidator.isIanaTimezone(timezone)) {
            throw new BizException(ResponseCode.PARAM_ERROR, TIMEZONE_REJECTED);
        }
        return ZoneId.of(timezone).getId();
    }

    private static JsonNode readObject(String paramsJson) {
        if (paramsJson == null || paramsJson.isBlank()) {
            return OBJECT_MAPPER.createObjectNode();
        }
        JsonNode root;
        try {
            root = OBJECT_MAPPER.readValue(paramsJson, JsonNode.class);
        } catch (Exception ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        if (root == null || !root.isObject()) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        return root;
    }

    private static Map<String, BigDecimal> readDecimalMap(JsonNode node, boolean amount) {
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            return values;
        }
        if (!node.isObject()) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            BigDecimal value = readNumber(node.get(key));
            if (value.compareTo(BigDecimal.ZERO) < 0) {
                throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
            }
            if (amount && value.scale() > 2) {
                throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
            }
            values.put(key, value);
        }
        return values;
    }

    private static BigDecimal optionalRate(JsonNode root, String key, String defaultValue) {
        if (!root.has(key) || root.get(key) == null || root.get(key).isNull()) {
            return new BigDecimal(defaultValue);
        }
        BigDecimal value = readNumber(root.get(key));
        if (value.compareTo(BigDecimal.ZERO) < 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        return value;
    }

    private static String optionalPriceChoice(JsonNode root, String defaultValue) {
        if (!root.has("priceChoice") || root.get("priceChoice") == null || root.get("priceChoice").isNull()) {
            return defaultValue;
        }
        JsonNode node = root.get("priceChoice");
        if (!node.isTextual()) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        String value = node.asText();
        if (!PRICE_CHOICES.contains(value)) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        return value;
    }

    private static BigDecimal readNumber(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isTextual()) {
            try {
                return new BigDecimal(node.asText().trim());
            } catch (NumberFormatException ex) {
                throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
            }
        }
        throw new BizException(ResponseCode.PARAM_ERROR, PARAM_FORMAT);
    }

    public record MergedCosts(FrozenInput.FrozenCosts costs, String priceChoice) {
    }
}
