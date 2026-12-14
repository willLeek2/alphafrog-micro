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
        return bounded == null || bounded.isBlank() ? null : bounded;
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
        int count = firstArraySize(data, "hits", "results", "items", "documents", "matches");
        if (count >= 0) {
            return prefix + "，命中 " + count + " " + unit;
        }
        return prefix + "完成";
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
                safeArg(context.arguments(), "ts_code"),
                safeArg(context.arguments(), "asset_code"),
                safeArg(context.arguments(), "index_code"),
                safeArg(context.arguments(), "code"));
        int count = firstArraySize(data, "items", "rows", "list", "daily", "records", "data");
        if (count < 0) {
            JsonNode total = data == null ? null : data.get("total");
            if (total != null && total.isNumber()) {
                count = total.asInt();
            }
        }
        if (count < 0) {
            return label + "完成";
        }
        JsonNode rows = firstArray(data, "items", "rows", "list", "daily", "records", "data");
        String range = dateRange(rows);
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
        String text = joinNonBlank(context.errorCode(), context.errorMessage(), context.output());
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
        Object value = arguments.get("query");
        if (value == null) {
            return "";
        }
        // 检索词单独按 28 个码点的核心窗口截断；safeArg 的 24 码点标签上限只用于来源与代码等短标签。
        return DisplayTextTruncator.truncateQuery(String.valueOf(value),
                DisplayTextTruncator.QUERY_MAX_CODE_POINTS);
    }

    private static String safeArg(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return "";
        }
        Object value = arguments.get(key);
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        String cleaned = DisplayTextTruncator.singleLine(text);
        if (cleaned == null || cleaned.isBlank()) {
            return "";
        }
        return DisplayTextTruncator.truncateCodePoints(cleaned, MAX_DETAIL_LABEL_CODE_POINTS);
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

    private static String dateRange(JsonNode rows) {
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            return "";
        }
        String first = rowDate(rows.get(0));
        String last = rowDate(rows.get(rows.size() - 1));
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
            JsonNode value = row.get(key);
            if (value != null && !value.isNull() && !value.asText("").isBlank()) {
                return DisplayTextTruncator.truncateCodePoints(value.asText().trim(), 16);
            }
        }
        return "";
    }

    private static String formatSeconds(long millis) {
        double seconds = millis / 1000.0;
        return String.format(Locale.ROOT, "%.1fs", seconds);
    }

    private static String joinNonBlank(String... values) {
        StringBuilder builder = new StringBuilder();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                if (builder.length() > 0) {
                    builder.append(' ');
                }
                builder.append(value);
            }
        }
        return builder.toString();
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
