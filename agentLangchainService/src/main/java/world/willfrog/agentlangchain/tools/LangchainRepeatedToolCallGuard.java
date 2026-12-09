package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class LangchainRepeatedToolCallGuard {

    static final int DEFAULT_MAX_IDENTICAL_CALLS = 2;
    private static final Set<String> GUARDED_DATABASE_TOOLS = Set.of(
            "getStockInfo",
            "getStockDaily",
            "searchStock",
            "searchFund",
            "getIndexInfo",
            "getIndexDaily",
            "searchIndex",
            "searchAssetInfo",
            "getTradingDaysSummary",
            "isTradingDay",
            "getExchangeAssetDaily",
            "getOffExchangeAssetDaily",
            "getEtfAdj",
            "getListedAssetShareSize",
            "getFinancialReport"
    );

    private LangchainRepeatedToolCallGuard() {
    }

    static Decision beforeInvoke(String toolName, Map<String, Object> arguments, ObjectMapper objectMapper) {
        Decision facts = beforeInvokeFacts(toolName, arguments, objectMapper);
        if (facts.blocked()) {
            return Decision.blocked(toolName, facts.count(), repeatedToolCallError(toolName, facts.count(), objectMapper));
        }
        if (facts.repeated()) {
            return Decision.repeated(toolName, facts.count(), repeatedHint(toolName, facts.count()));
        }
        return facts;
    }

    /**
     * 调用前只预览「若这次执行成功，累计次数会变成多少」，不改计数。
     *
     * <p>wouldBe = 当前已成功次数 + 1。第 1 次 allowed，第 2 次 repeated 但仍允许执行，
     * 第 3 次（wouldBe &gt; {@link #DEFAULT_MAX_IDENTICAL_CALLS}）blocked。
     * 真正累加发生在 {@link #afterSuccessfulInvoke}。</p>
     */
    static Decision beforeInvokeFacts(String toolName, Map<String, Object> arguments, ObjectMapper objectMapper) {
        if (!isGuardedDatabaseTool(toolName)) {
            return Decision.allowed(toolName, 1);
        }
        LangchainToolCallSignature signature = signatureOf(toolName, arguments, objectMapper);
        int current = LangchainRepeatedToolCallContext.currentOrCreate().peek(signature);
        int wouldBe = current + 1;
        if (wouldBe > DEFAULT_MAX_IDENTICAL_CALLS) {
            return Decision.blocked(toolName, wouldBe, "");
        }
        if (wouldBe > 1) {
            return Decision.repeated(toolName, wouldBe, "");
        }
        return Decision.allowed(toolName, wouldBe);
    }

    /**
     * 工具本体已经执行完毕后累加重复计数，且只统计受保护的数据库查询工具。
     *
     * <p>调用方必须在 invokeWithMeta / 工具本体返回之后调用。重复拦截、限流拒绝、
     * 排队超时等未真正执行的路径不得调用本方法，否则被拒绝的请求会占掉成功配额。</p>
     */
    static void afterSuccessfulInvoke(String toolName, Map<String, Object> arguments, ObjectMapper objectMapper) {
        if (!isGuardedDatabaseTool(toolName)) {
            return;
        }
        LangchainRepeatedToolCallContext.currentOrCreate().increment(signatureOf(toolName, arguments, objectMapper));
    }

    private static LangchainToolCallSignature signatureOf(String toolName,
                                                          Map<String, Object> arguments,
                                                          ObjectMapper objectMapper) {
        return new LangchainToolCallSignature(
                toolName == null ? "" : toolName,
                canonicalArguments(arguments, objectMapper));
    }

    private static boolean isGuardedDatabaseTool(String toolName) {
        return toolName != null && GUARDED_DATABASE_TOOLS.contains(toolName);
    }

    private static String canonicalArguments(Map<String, Object> arguments, ObjectMapper objectMapper) {
        try {
            Object canonical = canonicalize(arguments == null ? Map.of() : arguments);
            return objectMapper.writeValueAsString(canonical);
        } catch (Exception ignored) {
            return String.valueOf(arguments);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            for (Object item : list) {
                result.add(canonicalize(item));
            }
            return result;
        }
        return value;
    }

    private static String repeatedToolCallError(String toolName, int count, ObjectMapper objectMapper) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("code", "REPEATED_TOOL_CALL");
        payload.put("message", "repeated_tool_call: same tool and arguments were called repeatedly");
        payload.put("tool_name", toolName == null ? "" : toolName);
        payload.put("repeat_count", count);
        payload.put("_retry_hint_", repeatedHint(toolName, count));
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ignored) {
            return "{\"success\":false,\"code\":\"REPEATED_TOOL_CALL\",\"message\":\"repeated_tool_call\"}";
        }
    }

    private static String repeatedHint(String toolName, int count) {
        String name = toolName == null || toolName.isBlank() ? "the same tool" : toolName;
        return "Do not call " + name + " again with identical arguments. "
                + "Use the previous tool result, change arguments, or summarize/fail. "
                + "repeat_count=" + count;
    }

    record Decision(String toolName, int count, boolean blocked, boolean repeated, String outputOrHint) {
        static Decision allowed(String toolName, int count) {
            return new Decision(toolName, count, false, false, "");
        }

        static Decision repeated(String toolName, int count, String hint) {
            return new Decision(toolName, count, false, true, hint);
        }

        static Decision blocked(String toolName, int count, String output) {
            return new Decision(toolName, count, true, true, output);
        }
    }
}
