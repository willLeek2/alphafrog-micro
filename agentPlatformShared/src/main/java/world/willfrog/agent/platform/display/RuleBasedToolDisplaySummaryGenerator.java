package world.willfrog.agent.platform.display;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 纯规则的工具中文短名与单行摘要生成器。
 *
 * <p>不调用大模型、不发起任何网络请求。摘要会被压缩成单行、脱敏疑似凭证，并保证脱敏后不超过
 * 256 个 UTF-16 编码单元（与网关 boundedDisplayText 的限制对齐）。</p>
 */
@Component
public class RuleBasedToolDisplaySummaryGenerator implements ToolDisplaySummaryGenerator {

    static final String THROTTLE_REJECTED = "触发并发限流保护，本次未执行";
    static final String BUDGET_EXCEEDED = "单个工具的调用次数上限已用满，已跳过";
    static final String EXTERNAL_TIMEOUT = "外部接口超时，未获取到有效结果";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_PARSE_CHARS = 200_000;
    private static final int MAX_DETAIL_LABEL_CODE_POINTS = 24;
    private static final Pattern FILE_LIKE = Pattern.compile(
            "(?i)[\\w.-]+\\.(?:png|jpg|jpeg|svg|pdf|csv|xlsx|xls|json|html|md)");
    private static final String REDACTION = CredentialRedactor.REDACTION_TEXT;

    @Override
    public ToolDisplaySummaryResult generate(ToolDisplaySummaryContext context) {
        if (context == null) {
            return new ToolDisplaySummaryResult(null, null);
        }
        String displayName = normalizeDisplayName(context.displayName());
        String label = displayName != null ? displayName : normalizeToolName(context.toolName());
        String rawSummary = context.startPhase()
                ? buildStartSummary(context, label)
                : buildFinishSummary(context, label);
        String summary = finishText(rawSummary);
        return new ToolDisplaySummaryResult(displayName, summary);
    }

    /** 统一收口：单行、脱敏、脱敏后长度上限 256。 */
    public static String finishText(String text) {
        if (text == null) {
            return null;
        }
        String singleLine = DisplayTextTruncator.singleLine(text);
        if (singleLine == null || singleLine.isBlank()) {
            return null;
        }
        String scrubbed = CredentialRedactor.scrubFinal(singleLine);
        String bounded = DisplayTextTruncator.boundUtf16(scrubbed,
                DisplayTextTruncator.SUMMARY_MAX_UTF16_UNITS);
        String cleaned = trimPartialRedactionMarker(scrubbed, bounded);
        return cleaned == null || cleaned.isBlank() ? null : cleaned;
    }

    private String buildStartSummary(ToolDisplaySummaryContext context, String label) {
        String toolName = normalizeToolName(context.toolName());
        String query = queryExcerpt(context.arguments());
        return switch (toolName) {
            case "searchWeb" -> {
                String source = safeArg(context.arguments(), "backend");
                if (!query.isEmpty()) {
                    yield "正在搜索「" + query + "」"
                            + (source.isEmpty() ? "" : "（来源：" + source + "）");
                }
                yield "正在网页搜索";
            }
            case "ragSearch" -> query.isEmpty() ? "正在知识库检索" : "正在检索「" + query + "」";
            case "executePython" -> "正在执行 Python 计算";
            case "queryDataset" -> "正在执行数据集统计查询";
            case "queryMarketDb" -> "正在查询行情库";
            case "spawnSubAgent" -> "正在派发子任务";
            case "waitForSubAgent" -> "正在等待子任务";
            default -> "正在调用" + label;
        };
    }

    private String buildFinishSummary(ToolDisplaySummaryContext context, String label) {
        if (context.rejectedByThrottle()) {
            return THROTTLE_REJECTED;
        }
        if (context.budgetExceeded() || mentions(context, "TOOL_CALL_BUDGET_EXCEEDED")) {
            return BUDGET_EXCEEDED;
        }
        if (!context.success()) {
            if (looksLikeTimeout(context)) {
                return EXTERNAL_TIMEOUT;
            }
            return label + "调用失败";
        }
        String toolName = normalizeToolName(context.toolName());
        JsonNode root = parseJson(context.output());
        JsonNode data = root == null ? null
                : (root.has("data") && root.get("data").isObject() ? root.get("data") : root);
        String summary = switch (toolName) {
            case "searchWeb" -> searchSummary(context, data, "网页搜索", "条外部资讯");
            case "ragSearch" -> searchSummary(context, data, "知识库检索", "条资料");
            case "executePython" -> pythonSummary(context, root, data);
            case "getExchangeAssetDaily", "getOffExchangeAssetDaily", "getStockDaily",
                 "getIndexDaily", "getSpecialAssetDaily" -> dailySummary(context, data, label);
            default -> genericSuccessSummary(context, data, label);
        };
        return summary == null || summary.isBlank() ? label + "完成" : summary;
    }

    private String searchSummary(ToolDisplaySummaryContext context, JsonNode data,
                                 String label, String unit) {
        String query = queryExcerpt(context.arguments());
        String prefix = label + (query.isEmpty() ? "" : "「" + query + "」");
        int count = summaryHitCount(data);
        if (count < 0) {
            count = firstArraySize(data, "hits", "results", "items", "documents", "matches");
        }
        if (count >= 0) {
            return prefix + "，命中 " + count + " " + unit;
        }
        return prefix + "完成";
    }

    private static int summaryHitCount(JsonNode data) {
        if (data == null || !data.isObject()) {
            return -1;
        }
        return integerField(data.get("summary"), "hit_count");
    }

    private static int integerField(JsonNode node, String key) {
        if (node == null || !node.isObject()) {
            return -1;
        }
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return -1;
        }
        if (value.isIntegralNumber()) {
            return Math.max(0, value.asInt());
        }
        if (value.isTextual()) {
            try {
                return Math.max(0, Integer.parseInt(value.asText().trim()));
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    private String pythonSummary(ToolDisplaySummaryContext context, JsonNode root, JsonNode data) {
        StringBuilder builder = new StringBuilder("执行 Python 计算完成");
        List<String> details = new ArrayList<>();
        int files = pythonOutputFileCount(root, data, context.output());
        if (files > 0) {
            details.add("生成 " + files + " 份图表/数据文件");
        }
        if (context.durationMillis() != null && context.durationMillis() >= 0) {
            details.add("耗时 " + formatSeconds(context.durationMillis()));
        }
        if (!details.isEmpty()) {
            builder.append("（").append(String.join("，", details)).append("）");
        }
        return builder.toString();
    }

    private int pythonOutputFileCount(JsonNode root, JsonNode data, String output) {
        int count = firstArraySize(data, "files", "artifacts", "output_files", "generated_files",
                "charts", "images");
        if (count >= 0) {
            return count;
        }
        count = firstArraySize(root, "files", "artifacts", "output_files", "generated_files",
                "charts", "images");
        if (count >= 0) {
            return count;
        }
        if (output == null || output.isBlank()) {
            return -1;
        }
        Matcher matcher = FILE_LIKE.matcher(output);
        Set<String> names = new LinkedHashSet<>();
        while (matcher.find() && names.size() < 50) {
            names.add(matcher.group().toLowerCase(Locale.ROOT));
        }
        return names.isEmpty() ? -1 : names.size();
    }

    private String dailySummary(ToolDisplaySummaryContext context, JsonNode data, String label) {
        String code = firstNonBlank(
                safeArg(context.arguments(), "tsCode"),
                safeArg(context.arguments(), "ts_code"),
                safeArg(context.arguments(), "asset_code"),
                safeArg(context.arguments(), "index_code"),
                safeArg(context.arguments(), "code"));
        int count = integerField(data, "rows");
        if (count < 0) {
            count = integerField(data, "total");
        }
        if (count < 0) {
            count = firstArraySize(data, "items", "rows", "list", "daily", "records", "data");
        }
        if (count < 0) {
            count = batchDailyRowCount(data);
        }
        if (count < 0) {
            return label + "完成";
        }
        JsonNode rows = firstArray(data, "items", "rows", "list", "daily", "records", "data");
        String range = explicitDateRange(data);
        if (range.isEmpty()) {
            range = dateRange(rows);
        }
        StringBuilder builder = new StringBuilder();
        builder.append("获取 ");
        if (!code.isEmpty()) {
            builder.append(code).append(' ');
        }
        builder.append("日线 ").append(count).append(" 条");
        if (!range.isEmpty()) {
            builder.append("（").append(range).append("）");
        }
        return builder.toString();
    }

    /**
     * 批量日线查询把每只资产的结果放在 data.results[] 里，每项再带自己的 data.rows。
     * 这里把所有成功项的行数相加，避免把资产个数误当成日线条数，也避免退化成「XX完成」。
     */
    private static int batchDailyRowCount(JsonNode data) {
        if (data == null || !data.isObject()) {
            return -1;
        }
        JsonNode results = data.get("results");
        if (results == null || !results.isArray() || results.isEmpty()) {
            return -1;
        }
        int total = 0;
        boolean found = false;
        for (JsonNode item : results) {
            JsonNode itemData = item != null && item.isObject() && item.has("data")
                    ? item.get("data") : item;
            if (itemData == null || itemData.isNull() || itemData.isMissingNode()) {
                continue;
            }
            int itemCount = integerField(itemData, "rows");
            if (itemCount < 0) {
                itemCount = firstArraySize(itemData, "items", "rows", "list", "daily", "records", "data");
            }
            if (itemCount >= 0) {
                total += itemCount;
                found = true;
            }
        }
        return found ? total : -1;
    }

    private String genericSuccessSummary(ToolDisplaySummaryContext context, JsonNode data, String label) {
        int count = firstArraySize(data, "items", "rows", "results", "hits", "records", "list", "data");
        if (count >= 0) {
            return label + "完成（返回 " + count + " 条）";
        }
        if (data != null && data.isArray()) {
            return label + "完成（返回 " + data.size() + " 条）";
        }
        return label + "完成";
    }

    private boolean looksLikeTimeout(ToolDisplaySummaryContext context) {
        String text = joinDistinctNonBlank(context.errorCode(), context.errorMessage(), context.output());
        if (text.isBlank()) {
            return false;
        }
        String probe = text.length() > 4000 ? text.substring(0, 4000) : text;
        String lower = probe.toLowerCase(Locale.ROOT);
        return lower.contains("timeout") || lower.contains("timed out") || lower.contains("timed_out")
                || probe.contains("超时") || lower.contains("http_504");
    }

    private boolean mentions(ToolDisplaySummaryContext context, String token) {
        return containsToken(context.errorCode(), token)
                || containsToken(context.errorMessage(), token)
                || containsToken(context.output(), token);
    }

    private static boolean containsToken(String text, String token) {
        return text != null && !text.isBlank() && text.length() <= MAX_PARSE_CHARS
                && text.contains(token);
    }

    private String queryExcerpt(Map<String, Object> arguments) {
        if (arguments == null) {
            return "";
        }
        Object value = arguments.get("queryText");
        if (value == null || String.valueOf(value).isBlank()) {
            value = arguments.get("query");
        }
        if (value == null) {
            return "";
        }
        // 检索词先对完整原文脱敏，再按 28 个码点的核心窗口截断；否则长形状化密钥会在截断到阈值以下后逃过脱敏。
        String scrubbed = CredentialRedactor.scrubFinal(String.valueOf(value));
        String truncated = DisplayTextTruncator.truncateQuery(scrubbed,
                DisplayTextTruncator.QUERY_MAX_CODE_POINTS);
        return trimPartialRedactionMarker(scrubbed, truncated);
    }

    private static String safeArg(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return "";
        }
        Object value = arguments.get(key);
        if (value == null) {
            return "";
        }
        String scrubbed = CredentialRedactor.scrubFinal(String.valueOf(value));
        String cleaned = DisplayTextTruncator.singleLine(scrubbed);
        if (cleaned == null || cleaned.isBlank()) {
            return "";
        }
        String truncated = DisplayTextTruncator.truncateCodePoints(cleaned, MAX_DETAIL_LABEL_CODE_POINTS);
        return trimPartialRedactionMarker(scrubbed, truncated);
    }

    /**
     * 脱敏占位符落在截断边界时去掉半截占位符，只保留省略号，避免显示残缺的星号文本。
     * 只对原文里确实出现过完整占位符的文本生效，普通文本以星号结尾时保持原样。
     */
    private static String trimPartialRedactionMarker(String scrubbedSource, String truncated) {
        if (scrubbedSource == null || truncated == null
                || !scrubbedSource.contains(REDACTION)
                || !truncated.endsWith(DisplayTextTruncator.ELLIPSIS)) {
            return truncated;
        }
        String body = truncated.substring(0,
                truncated.length() - DisplayTextTruncator.ELLIPSIS.length());
        if (body.endsWith(REDACTION)) {
            return truncated;
        }
        int maxPrefix = Math.min(body.length(), REDACTION.length() - 1);
        for (int length = maxPrefix; length >= 3; length--) {
            if (REDACTION.startsWith(body.substring(body.length() - length))) {
                return body.substring(0, body.length() - length) + DisplayTextTruncator.ELLIPSIS;
            }
        }
        return truncated;
    }

    private static JsonNode parseJson(String output) {
        if (output == null || output.isBlank() || output.length() > MAX_PARSE_CHARS) {
            return null;
        }
        String trimmed = output.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return null;
        }
        try {
            return MAPPER.readTree(trimmed);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int firstArraySize(JsonNode node, String... keys) {
        JsonNode array = firstArray(node, keys);
        return array == null ? -1 : array.size();
    }

    private static JsonNode firstArray(JsonNode node, String... keys) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isArray()) {
            return node;
        }
        if (!node.isObject()) {
            return null;
        }
        for (String key : keys) {
            JsonNode candidate = node.get(key);
            if (candidate != null && candidate.isArray()) {
                return candidate;
            }
        }
        return null;
    }

    private static String explicitDateRange(JsonNode data) {
        String first = dateField(data, "start_date");
        String last = dateField(data, "end_date");
        return joinDateRange(first, last);
    }

    private static String dateRange(JsonNode rows) {
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            return "";
        }
        return joinDateRange(rowDate(rows.get(0)), rowDate(rows.get(rows.size() - 1)));
    }

    private static String joinDateRange(String first, String last) {
        if (first.isEmpty() && last.isEmpty()) {
            return "";
        }
        if (first.isEmpty()) {
            first = last;
        }
        if (last.isEmpty()) {
            last = first;
        }
        return first.equals(last) ? first : first + "–" + last;
    }

    private static String rowDate(JsonNode row) {
        if (row == null || !row.isObject()) {
            return "";
        }
        for (String key : List.of("trade_date", "tradeDate", "nav_date", "date", "end_date")) {
            String value = dateField(row, key);
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static String dateField(JsonNode node, String key) {
        if (node == null || !node.isObject()) {
            return "";
        }
        JsonNode value = node.get(key);
        if (value != null && !value.isNull() && !value.asText("").isBlank()) {
            String scrubbed = CredentialRedactor.scrubFinal(value.asText().trim());
            String truncated = DisplayTextTruncator.truncateCodePoints(scrubbed, 16);
            return trimPartialRedactionMarker(scrubbed, truncated);
        }
        return "";
    }

    private static String formatSeconds(long millis) {
        double seconds = millis / 1000.0;
        return String.format(Locale.ROOT, "%.1fs", seconds);
    }

    private static String joinDistinctNonBlank(String... values) {
        List<String> parts = new ArrayList<>();
        for (String value : values) {
            if (value != null && !value.isBlank() && !parts.contains(value)) {
                parts.add(value);
            }
        }
        return String.join(" ", parts);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static String normalizeDisplayName(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String normalizeToolName(String value) {
        return value == null ? "工具" : value.trim();
    }
}
