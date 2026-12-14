package world.willfrog.agent.platform.display;

import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleBasedToolDisplaySummaryGeneratorTest {

    private final RuleBasedToolDisplaySummaryGenerator generator =
            new RuleBasedToolDisplaySummaryGenerator();

    @Test
    void startSearchWeb_usesChineseNameAndQuery() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forStart(
                "searchWeb", "网页搜索", Map.of("query", "新能源汽车产业链", "backend", "external_info"));
        ToolDisplaySummaryResult result = generator.generate(context);
        assertEquals("网页搜索", result.displayName());
        assertEquals("正在搜索「新能源汽车产业链」（来源：external_info）", result.displaySummary());
    }

    @Test
    void startSearchWeb_longQueryWithEmojiAndNewlineIsTruncatedSafely() {
        String query = "新能源汽车产业链😀😀😀\n上中下游重点公司的盈利变化，并给出结论";
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forStart(
                "searchWeb", "网页搜索", Map.of("query", query, "backend", "external_info"));
        ToolDisplaySummaryResult result = generator.generate(context);
        String summary = result.displaySummary();
        assertNotNull(summary);
        assertFalse(summary.contains("\n"));
        assertTrue(summary.contains("…"));
        assertNoLoneSurrogate(summary);
        assertTrue(summary.length() <= 256);
        int queryStart = summary.indexOf("「") + 1;
        int queryEnd = summary.indexOf("」");
        assertTrue(queryEnd > queryStart);
        String snippet = summary.substring(queryStart, queryEnd);
        assertTrue(snippet.codePointCount(0, snippet.length()) <= 29);
    }

    @Test
    void longQuery_usesFull28CodePointWindow() {
        String query = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十"; // 30 个码点
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forStart(
                "searchWeb", "网页搜索", Map.of("query", query, "backend", "external_info"));
        String summary = generator.generate(context).displaySummary();
        assertNotNull(summary);
        String expected = query.substring(0, 28) + "…";
        assertEquals("正在搜索「" + expected + "」（来源：external_info）", summary);
        assertEquals(29, expected.codePointCount(0, expected.length()));
    }

    @Test
    void longShapedSecretsInQueryAreScrubbedBeforeTruncation() {
        String github = "github_pat_11ABCDEFG0ABCDEFGHIJ_abcdefghijklmnopqrstuvwx";
        String aiZa = "AIzaSyD-ABCDEFGHIJ-0123456789abcdefghij";
        String sk = "sk-abcdefgh-ijklmnopqrstuvwxyz0123456789";
        for (String secret : new String[]{github, aiZa, sk}) {
            ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forStart(
                    "searchWeb", "网页搜索", Map.of("query", secret, "backend", "external_info"));
            String summary = generator.generate(context).displaySummary();
            assertNotNull(summary);
            assertTrue(summary.contains("***REDACTED***"), "secret must be redacted: " + summary);
            assertFalse(summary.contains("github_pat"), summary);
            assertFalse(summary.contains("AIzaSyD"), summary);
            assertFalse(summary.contains("sk-abcdefgh"), summary);
        }
    }

    @Test
    void secretInShortArgumentIsScrubbedBeforeLabelTruncation() {
        // github_pat_ 形状密钥长于 24 码点截断窗口；先截断会把密钥截短到脱敏规则最小长度以下而漏掉。
        String secret = "github_pat_11ABCDEFG0ABCDEFGHIJ_abcdefghijklmnopqrstuvwx";
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forStart(
                "searchWeb", "网页搜索",
                Map.of("query", "新能源汽车", "backend", secret));
        String summary = generator.generate(context).displaySummary();
        assertNotNull(summary);
        assertFalse(summary.contains("github_pat"), summary);
        assertTrue(summary.contains("***REDACTED***"), summary);
    }

    @Test
    void longShapedSecretInDailyDateIsScrubbedBeforeTruncation() {
        String secret = "github_pat_11ABCDEFG0ABCDEFGHIJ_abcdefghijklmnopqrstuvwx";
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "getExchangeAssetDaily", "场内资产日线",
                Map.of("ts_code", "510300.SH"),
                "{\"ok\":true,\"data\":{\"items\":["
                        + "{\"trade_date\":\"" + secret + "\"},"
                        + "{\"trade_date\":\"20241231\"}]}}",
                true, false, false, null, null, 50L);
        String summary = generator.generate(context).displaySummary();
        assertNotNull(summary);
        assertFalse(summary.contains("github_pat"), summary);
        assertTrue(summary.contains("***REDACTED***"), summary);
    }

    @Test
    void finishSearchWeb_reportsHitCount() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "searchWeb", "网页搜索", Map.of("query", "新能源汽车产业链"),
                "{\"ok\":true,\"data\":{\"hits\":[{},{},{}]}}",
                true, false, false, null, null, 1200L);
        ToolDisplaySummaryResult result = generator.generate(context);
        assertEquals("网页搜索「新能源汽车产业链」，命中 3 条外部资讯", result.displaySummary());
    }

    @Test
    void startRagSearch_usesRealQueryTextAndTruncatesLongQuery() {
        String query = "新能源汽车动力电池回收行业2026年市场规模与政策分析报告节选";
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forStart(
                "ragSearch", "知识库检索", Map.of("queryText", query));
        String summary = generator.generate(context).displaySummary();
        assertNotNull(summary);
        String expected = query.substring(0, 28) + "…";
        assertEquals("正在检索「" + expected + "」", summary);
        assertEquals(29, expected.codePointCount(0, expected.length()));
    }

    @Test
    void finishRagSearch_usesSummaryHitCountAndRealOutputShape() {
        String output = "{\"ok\":true,\"tool\":\"ragSearch\",\"data\":{"
                + "\"query\":\"新能源汽车动力电池回收行业2026年市场规模\","
                + "\"summary\":{\"hit_count\":10,\"visible_count\":2,\"omitted_count\":8},"
                + "\"top_refs\":[{\"ref_id\":\"rag_ref_001\"},{\"ref_id\":\"rag_ref_002\"}]}}";
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "ragSearch", "知识库检索",
                Map.of("queryText", "新能源汽车动力电池回收行业2026年市场规模"),
                output, true, false, false, null, null, 200L);
        assertEquals("知识库检索「新能源汽车动力电池回收行业2026年市场规模」，命中 10 条资料",
                generator.generate(context).displaySummary());
    }

    @Test
    void finishRagSearch_fallsBackToResultArrayWhenSummaryMissing() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "ragSearch", "知识库检索", Map.of("queryText", "研报摘要"),
                "{\"ok\":true,\"data\":{\"results\":[{},{}]}}",
                true, false, false, null, null, 200L);
        assertEquals("知识库检索「研报摘要」，命中 2 条资料",
                generator.generate(context).displaySummary());
    }


    @Test
    void finishExecutePython_reportsFilesAndDuration() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "executePython", "Python 计算与绘图", Map.of(),
                "{\"ok\":true,\"data\":{\"files\":[{\"name\":\"a.png\"},{\"name\":\"b.csv\"}]}}",
                true, false, false, null, null, 1800L);
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）",
                generator.generate(context).displaySummary());
    }

    @Test
    void finishAsyncExecutePython_reportsFilesAndDuration() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forAsync(
                "executePython", "Python 计算与绘图",
                "{\"ok\":true,\"data\":{\"artifacts\":[{\"path\":\"x.png\"}]}}",
                true, null, null, 2500L);
        assertEquals("执行 Python 计算完成（生成 1 份图表/数据文件，耗时 2.5s）",
                generator.generate(context).displaySummary());
    }

    @Test
    void finishStockDaily_usesRealTsCodeRowsAndExplicitDates() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "getStockDaily", "股票历史日线",
                Map.of("tsCode", "600519.SH", "startDateStr", "20260105", "endDateStr", "20260630"),
                "{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{"
                        + "\"ts_code\":\"600519.SH\",\"start_date\":\"20260105\",\"end_date\":\"20260630\","
                        + "\"rows\":116,\"fields\":[\"ts_code\",\"trade_date\",\"close\"],"
                        + "\"preview_rows\":[{\"trade_date\":\"20260105\"},{\"trade_date\":\"20260630\"}]}}",
                true, false, false, null, null, 50L);
        assertEquals("获取 600519.SH 日线 116 条（20260105–20260630）",
                generator.generate(context).displaySummary());
    }

    @Test
    void finishExchangeAssetDaily_usesRealTsCodeAndExplicitDates() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "getExchangeAssetDaily", "场内资产日线",
                Map.of("tsCode", "510300.SH", "assetType", "etf",
                        "startDate", "20240101", "endDate", "20241231"),
                "{\"ok\":true,\"tool\":\"getExchangeAssetDaily\",\"data\":{"
                        + "\"ts_code\":\"510300.SH\",\"start_date\":\"20240101\",\"end_date\":\"20241231\","
                        + "\"rows\":242,\"asset_type\":\"etf\","
                        + "\"preview_rows\":[{\"trade_date\":\"20240101\"},{\"trade_date\":\"20241231\"}]}}",
                true, false, false, null, null, 50L);
        assertEquals("获取 510300.SH 日线 242 条（20240101–20241231）",
                generator.generate(context).displaySummary());
    }

    @Test
    void finishDailyTool_fallsBackToLegacyKeysAndRowsArrayDates() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "getExchangeAssetDaily", "场内资产日线",
                Map.of("ts_code", "510300.SH", "startDate", "20240101", "endDate", "20241231"),
                "{\"ok\":true,\"data\":{\"items\":["
                        + "{\"trade_date\":\"20240101\"},"
                        + "{\"trade_date\":\"20240601\"},"
                        + "{\"trade_date\":\"20241231\"}]}}",
                true, false, false, null, null, 50L);
        assertEquals("获取 510300.SH 日线 3 条（20240101–20241231）",
                generator.generate(context).displaySummary());
    }

    @Test
    void finishIndexDailyBatch_sumsRowsAcrossResults() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "getIndexDaily", "指数历史日线",
                Map.of("tsCode", "000300.SH,000001.SH", "startDateStr", "20260101", "endDateStr", "20261214"),
                "{\"ok\":true,\"tool\":\"getIndexDaily\",\"data\":{\"mode\":\"batch\","
                        + "\"ts_codes\":[\"000300.SH\",\"000001.SH\"],"
                        + "\"start_date\":\"20260101\",\"end_date\":\"20261214\","
                        + "\"results\":["
                        + "{\"ts_code\":\"000300.SH\",\"ok\":true,\"data\":{\"ts_code\":\"000300.SH\",\"rows\":120}},"
                        + "{\"ts_code\":\"000001.SH\",\"ok\":true,\"data\":{\"ts_code\":\"000001.SH\",\"rows\":113}}],"
                        + "\"success_count\":2,\"failure_count\":0}}",
                true, false, false, null, null, 80L);
        assertEquals("获取 000300.SH,000001.SH 日线 233 条（20260101–20261214）",
                generator.generate(context).displaySummary());
    }

    @Test
    void failureTemplates_coverThrottleBudgetTimeoutAndGeneric() {
        ToolDisplaySummaryContext throttle = ToolDisplaySummaryContext.forFinish(
                "searchWeb", "网页搜索", Map.of("query", "q"), "{}",
                false, true, false, "TOOL_WEIGHT_LIMIT_EXCEEDED", "busy", 0L);
        assertEquals("触发并发限流保护，本次未执行", generator.generate(throttle).displaySummary());

        ToolDisplaySummaryContext budget = ToolDisplaySummaryContext.forFinish(
                "searchWeb", "网页搜索", Map.of("query", "q"),
                "{\"ok\":false,\"error\":{\"code\":\"TOOL_CALL_BUDGET_EXCEEDED\"}}",
                false, false, true, null, null, 0L);
        assertEquals("单个工具的调用次数上限已用满，已跳过",
                generator.generate(budget).displaySummary());

        ToolDisplaySummaryContext timeout = ToolDisplaySummaryContext.forFinish(
                "executePython", "Python 计算与绘图", Map.of(),
                "{\"ok\":false,\"error\":{\"code\":\"TIMEOUT\"}}",
                false, false, false, "TIMEOUT", "request timed out", 30000L);
        assertEquals("外部接口超时，未获取到有效结果",
                generator.generate(timeout).displaySummary());

        ToolDisplaySummaryContext generic = ToolDisplaySummaryContext.forFinish(
                "searchWeb", "网页搜索", Map.of("query", "q"),
                "{\"ok\":false}", false, false, false, "UPSTREAM_ERROR", "boom", 10L);
        assertEquals("网页搜索调用失败", generator.generate(generic).displaySummary());
    }

    @Test
    void summary_redactsCredentialAndBoundsLengthAfterRedaction() {
        String raw = "x".repeat(250) + " token=secret-value";
        String bounded = RuleBasedToolDisplaySummaryGenerator.finishText(raw);
        assertNotNull(bounded);
        assertTrue(bounded.length() <= 256);
        assertFalse(bounded.contains("secret-value"));
        assertTrue(bounded.contains("***REDACTED***") || bounded.length() <= 256);

        String emoji = RuleBasedToolDisplaySummaryGenerator.finishText("😀".repeat(300));
        assertNotNull(emoji);
        assertTrue(emoji.length() <= 256);
        assertNoLoneSurrogate(emoji);
        assertTrue(emoji.endsWith("…"));
    }

    @Test
    void unknownToolWithoutDisplayName_returnsNullDisplayNameAndFallsBackToToolName() {
        ToolDisplaySummaryResult result = generator.generate(
                ToolDisplaySummaryContext.forStart("customTool", null, Map.of()));
        assertNull(result.displayName());
        assertEquals("正在调用customTool", result.displaySummary());
    }

    @Test
    void finishExecutePython_asyncFormattedOutputFindsFilesAndDuration() {
        String output = "{\"ok\":true,\"tool\":\"executePython\",\"data\":{\"stdout\":\"图表已保存 chart.png，数据在 data.csv\"},\"error\":null}";
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forAsync(
                "executePython", "Python 计算与绘图", output, true, null, null, 2100L);
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 2.1s）",
                generator.generate(context).displaySummary());
    }

    @Test
    void timeout_http504CodeWithoutQuotesUsesExternalTimeoutTemplate() {
        ToolDisplaySummaryContext context = ToolDisplaySummaryContext.forFinish(
                "searchWeb", "网页搜索", Map.of("query", "q"), "{}",
                false, false, false, "HTTP_504", null, 3000L);
        assertEquals("外部接口超时，未获取到有效结果", generator.generate(context).displaySummary());
    }

    @Test
    void finishText_preservesSingleLineAndRedactsBearer() {
        String out = RuleBasedToolDisplaySummaryGenerator.finishText(
                "  Bearer test-secret-token-123456\n第二行  ");
        assertEquals("Bearer ***REDACTED*** 第二行", out);
    }

    private static void assertNoLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)));
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(ch));
            }
        }
    }
}
