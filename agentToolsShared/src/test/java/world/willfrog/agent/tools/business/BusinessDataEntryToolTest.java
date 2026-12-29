package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 统一业务数据入口：26 能力分发、参数校验与错误透传。 */
class BusinessDataEntryToolTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    // ------------------------------------------------------------------
    // 26 个能力逐项分发
    // ------------------------------------------------------------------

    @Test
    void dispatchesStockIndexCapabilities() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();

        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH", "name", "贵州茅台")));
        JsonNode info = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "stock_info.json");
        assertTrue(info.path("ok").asBoolean(), info.toString());
        assertEquals("json", info.path("data").path("format").asText());
        assertEquals("stock_info", info.path("data").path("capability").asText());
        verify(h.marketDataTools).getStockInfo("600519.SH");

        Map<String, Object> dailyData = new LinkedHashMap<>();
        dailyData.put("rows", 1);
        dailyData.put("fields", List.of("ts_code", "trade_date", "close"));
        dailyData.put("preview_rows", List.of(Map.of("ts_code", "600519.SH",
                "trade_date", "20260101", "close", 1500.5)));
        when(h.marketDataTools.getStockDaily("600519.SH", "20260101", "20260131", ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockDaily", dailyData));
        JsonNode daily = h.execute("stock_daily", Map.of("tsCode", "600519.SH",
                "startDateStr", "20260101", "endDateStr", "20260131"), "stock_daily.csv");
        assertTrue(daily.path("ok").asBoolean(), daily.toString());
        assertEquals("csv", daily.path("data").path("format").asText());
        verify(h.marketDataTools).getStockDaily("600519.SH", "20260101", "20260131", "");

        when(h.marketDataTools.getStockSwIndustryInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockSwIndustryInfo",
                        Map.of("count", 1, "items", List.of(Map.of("l1_name", "食品饮料")))));
        JsonNode sw = h.execute("stock_sw_industry", Map.of("tsCode", "600519.SH"), "sw.csv");
        assertTrue(sw.path("ok").asBoolean(), sw.toString());
        verify(h.marketDataTools).getStockSwIndustryInfo("600519.SH");

        when(h.marketDataTools.searchStock("茅台"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("searchStock",
                        Map.of("count", 1, "items", List.of(Map.of("ts_code", "600519.SH")))));
        assertTrue(h.execute("stock_search", Map.of("keyword", "茅台"), "stock_search.csv")
                .path("ok").asBoolean());
        verify(h.marketDataTools).searchStock("茅台");

        when(h.marketDataTools.searchIndex("沪深300", null, null))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("searchIndex",
                        Map.of("count", 1, "items", List.of(Map.of("ts_code", "000300.SH")))));
        assertTrue(h.execute("index_search", Map.of("keyword", "沪深300"), "index_search.csv")
                .path("ok").asBoolean());
        verify(h.marketDataTools).searchIndex("沪深300", null, null);

        when(h.marketDataTools.getIndexInfo("000300.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getIndexInfo",
                        Map.of("ts_code", "000300.SH", "name", "沪深300")));
        assertTrue(h.execute("index_info", Map.of("tsCode", "000300.SH"), "index_info.json")
                .path("ok").asBoolean());
        verify(h.marketDataTools).getIndexInfo("000300.SH");

        when(h.marketDataTools.getIndexDaily("000300.SH", "20260101", "20260131", ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getIndexDaily", dailyData));
        assertTrue(h.execute("index_daily", Map.of("tsCode", "000300.SH",
                "startDateStr", "20260101", "endDateStr", "20260131"), "index_daily.csv")
                .path("ok").asBoolean());
        verify(h.marketDataTools).getIndexDaily("000300.SH", "20260101", "20260131", "");

        when(h.marketDataTools.searchAssetInfo("茅台", "", "domestic", null, null))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("searchAssetInfo",
                        Map.of("count", 1, "items", List.of(Map.of("ts_code", "600519.SH")))));
        assertTrue(h.execute("asset_search", Map.of("query", "茅台"), "asset_search.csv")
                .path("ok").asBoolean());
        verify(h.marketDataTools).searchAssetInfo("茅台", "", "domestic", null, null);

        when(h.marketDataTools.getTradingDaysSummary("20260101", "20260131", "SSE"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getTradingDaysSummary",
                        Map.of("trading_days", 20)));
        assertTrue(h.execute("trading_days_summary", Map.of("startDate", "20260101",
                "endDate", "20260131"), "trading_days.json").path("ok").asBoolean());
        verify(h.marketDataTools).getTradingDaysSummary("20260101", "20260131", "SSE");

        when(h.marketDataTools.isTradingDay("20260105", "SSE"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("isTradingDay",
                        Map.of("is_trading_day", true)));
        assertTrue(h.execute("is_trading_day", Map.of("date", "20260105"), "is_trading.json")
                .path("ok").asBoolean());
        verify(h.marketDataTools).isTradingDay("20260105", "SSE");

        Map<String, Object> marketDb = new LinkedHashMap<>();
        marketDb.put("columns", List.of("a", "b"));
        marketDb.put("rows", List.of(List.of(1, "x")));
        marketDb.put("row_count", 1);
        marketDb.put("row_cap", 1000);
        marketDb.put("truncated", false);
        when(h.marketDbQueryTools.queryMarketDb("SELECT 1", ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("queryMarketDb", marketDb));
        JsonNode db = h.execute("market_db_query", Map.of("sql", "SELECT 1"), "market_db.csv");
        assertTrue(db.path("ok").asBoolean(), db.toString());
        assertEquals(List.of("a", "b"), BusinessDataEntryTestSupport.MAPPER.convertValue(
                db.path("data").path("columns"), List.class));
        verify(h.marketDbQueryTools).queryMarketDb("SELECT 1", "");
    }

    @Test
    void dispatchesFundAndMarketCapabilities() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();

        when(h.marketDataTools.searchFund("沪深300"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("searchFund",
                        Map.of("count", 1, "items", List.of(Map.of("ts_code", "510300.SH")))));
        assertTrue(h.execute("fund_search", Map.of("keyword", "沪深300"), "fund_search.csv")
                .path("ok").asBoolean());
        verify(h.marketDataTools).searchFund("沪深300");

        Map<String, Object> dailyData = new LinkedHashMap<>();
        dailyData.put("rows", 1);
        dailyData.put("fields", List.of("ts_code", "trade_date", "close"));
        dailyData.put("preview_rows", List.of(Map.of("ts_code", "510300.SH",
                "trade_date", "20260101", "close", 4.1)));
        when(h.marketDataTools.getExchangeAssetDaily("510300.SH", "etf", "20260101", "20260131",
                "raw_ohlc", null, null))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getExchangeAssetDaily", dailyData));
        assertTrue(h.execute("exchange_asset_daily", Map.of("tsCode", "510300.SH",
                "assetType", "etf", "startDate", "20260101", "endDate", "20260131"),
                "etf_daily.csv").path("ok").asBoolean());
        verify(h.marketDataTools).getExchangeAssetDaily("510300.SH", "etf", "20260101", "20260131",
                "raw_ohlc", null, null);

        when(h.marketDataTools.getOffExchangeAssetDaily("001186.OF", "20260101", "20260131", ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getOffExchangeAssetDaily",
                        Map.of("rows", 1, "preview_rows",
                                List.of(Map.of("nav_date", 20260101, "unit_nav", 1.2)))));
        assertTrue(h.execute("off_exchange_asset_daily", Map.of("tsCode", "001186.OF",
                "startDate", "20260101", "endDate", "20260131"),
                "off_exchange.csv").path("ok").asBoolean());
        verify(h.marketDataTools).getOffExchangeAssetDaily("001186.OF", "20260101", "20260131", "");

        when(h.marketDataTools.getEtfAdj("510300.SH", "20260101", "20260131"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getEtfAdj",
                        Map.of("rows", 1, "preview_rows",
                                List.of(Map.of("trade_date", 20260101, "adj_factor", 1.0)))));
        assertTrue(h.execute("etf_adj", Map.of("tsCode", "510300.SH",
                "startDate", "20260101", "endDate", "20260131"), "etf_adj.csv")
                .path("ok").asBoolean());
        verify(h.marketDataTools).getEtfAdj("510300.SH", "20260101", "20260131");

        when(h.marketDataTools.getListedAssetShareSize("510300.SH", "20260101", "20260131", ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getListedAssetShareSize",
                        Map.of("rows", 1, "preview_rows",
                                List.of(Map.of("trade_date", 20260101, "share_size", 100)))));
        assertTrue(h.execute("listed_asset_share_size", Map.of("tsCode", "510300.SH",
                "startDate", "20260101", "endDate", "20260131"),
                "share_size.csv").path("ok").asBoolean());
        verify(h.marketDataTools).getListedAssetShareSize("510300.SH", "20260101", "20260131", "");

        when(h.marketDataTools.getSpecialAssetDaily("113050.SH", "cb", "20260101", "20260131"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getSpecialAssetDaily",
                        Map.of("rows", 1, "preview_rows",
                                List.of(Map.of("ts_code", "113050.SH", "close", 120.0)))));
        assertTrue(h.execute("special_asset_daily", Map.of("tsCode", "113050.SH",
                "assetType", "cb", "startDate", "20260101", "endDate", "20260131"),
                "special.csv").path("ok").asBoolean());
        verify(h.marketDataTools).getSpecialAssetDaily("113050.SH", "cb", "20260101", "20260131");
    }

    @Test
    void dispatchesReportNewsAndKnowledgeCapabilities() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();

        when(h.marketDataTools.getFinancialReport("600519.SH", "income", "20250101", "20251231"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getFinancialReport",
                        Map.of("count", 1, "items", List.of(Map.of("report_type", "income")))));
        assertTrue(h.execute("financial_report", Map.of("tsCode", "600519.SH",
                "reportType", "income", "startPeriod", "20250101", "endPeriod", "20251231"),
                "report.csv").path("ok").asBoolean());
        verify(h.marketDataTools).getFinancialReport("600519.SH", "income", "20250101", "20251231");

        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));
        when(h.ragTools.ragSearch("业绩预告", "", "", "", 5))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("ragSearch",
                        Map.of("items", List.of(Map.of("title", "公告")))));
        assertTrue(h.execute("announcement_research_search", Map.of("queryText", "业绩预告"),
                "rag.json").path("ok").asBoolean());
        verify(h.ragTools).ragSearch("业绩预告", "", "", "", 5);

        when(h.ragTools.loadDocument("oss://bucket/doc.pdf"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("loadDocument",
                        Map.of("content", "正文", "next_cursor", "")));
        assertTrue(h.execute("load_document", Map.of("ossUrl", "oss://bucket/doc.pdf"),
                "doc.json").path("ok").asBoolean());
        verify(h.ragTools).loadDocument("oss://bucket/doc.pdf");

        when(h.searchTools.getUsMarketNews("AAPL.US", "", "", "", null))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getUsMarketNews",
                        Map.of("count", 1, "items", List.of(Map.of("id", 1, "title", "t")))));
        assertTrue(h.execute("us_market_news", Map.of("tickers", "AAPL.US"), "news.csv")
                .path("ok").asBoolean());
        verify(h.searchTools).getUsMarketNews("AAPL.US", "", "", "", null);

        when(h.financeMethodTools.resolveFinanceMethods("市盈率", ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("resolveFinanceMethods",
                        Map.of("methods", List.of())));
        assertTrue(h.execute("resolve_finance_methods", Map.of("query", "市盈率"),
                "methods.json").path("ok").asBoolean());
        verify(h.financeMethodTools).resolveFinanceMethods("市盈率", "");

        when(h.loadToolGuideTool.loadToolGuide("python_sandbox"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("loadToolGuide",
                        Map.of("topic", "python_sandbox", "content", "指南")));
        assertTrue(h.execute("load_tool_guide", Map.of("topic", "python_sandbox"),
                "guide.json").path("ok").asBoolean());
        verify(h.loadToolGuideTool).loadToolGuide("python_sandbox");

        when(h.listMyDataTool.listMyData("dataset", "", "", null, null, null, null, ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("listMyData",
                        Map.of("datasets", List.of(), "platform_objects", List.of())));
        assertTrue(h.execute("list_my_data", Map.of("query_type", "dataset"), "my_data.json")
                .path("ok").asBoolean());
        verify(h.listMyDataTool).listMyData("dataset", "", "", null, null, null, null, "");

        Map<String, Object> datasetData = new LinkedHashMap<>();
        datasetData.put("columns", List.of("x"));
        datasetData.put("rows", List.of(List.of(1)));
        when(h.datasetQueryTools.queryDataset("SELECT 1", "1", ""))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("queryDataset", datasetData));
        assertTrue(h.execute("query_dataset", Map.of("sql", "SELECT 1", "dataset_ids", "1"),
                "dataset.csv").path("ok").asBoolean());
        verify(h.datasetQueryTools).queryDataset("SELECT 1", "1", "");

        when(h.promoteDatasetTool.promoteDatasetToPlatform("1", "测试对象", "统一入口测试"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("promoteDatasetToPlatform",
                        Map.of("dataset_id", "ds-1", "dataset_number", 3)));
        JsonNode promoted = h.execute("promote_dataset", Map.of("dataset_id", "1",
                "name", "测试对象", "description", "统一入口测试"), "promote.json");
        assertTrue(promoted.path("ok").asBoolean(), promoted.toString());
        verify(h.promoteDatasetTool).promoteDatasetToPlatform("1", "测试对象", "统一入口测试");
    }

    @Test
    void advancedModeUsesToolRouterBranchMethods() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        Map<String, Object> indexParams = new LinkedHashMap<>();
        indexParams.put("keyword", "沪深300");
        indexParams.put("mode", "advanced");
        indexParams.put("advancedQuery", Map.of("conditions", List.of()));

        when(h.marketDataTools.searchIndexAdvanced(any())).thenReturn(
                BusinessDataEntryTestSupport.okEnvelope("searchIndex",
                        Map.of("row_count", 0, "preview_rows", List.of())));
        h.execute("index_search", new LinkedHashMap<>(indexParams), "adv_index.csv");
        verify(h.marketDataTools).searchIndexAdvanced(any());

        Map<String, Object> assetParams = new LinkedHashMap<>(indexParams);
        assetParams.remove("keyword");
        assetParams.put("query", "全部");
        when(h.marketDataTools.searchAssetInfoAdvanced(any())).thenReturn(
                BusinessDataEntryTestSupport.okEnvelope("searchAssetInfo",
                        Map.of("row_count", 0, "preview_rows", List.of())));
        h.execute("asset_search", new LinkedHashMap<>(assetParams), "adv_asset.csv");
        verify(h.marketDataTools).searchAssetInfoAdvanced(any());

        Map<String, Object> dailyParams = new LinkedHashMap<>(assetParams);
        dailyParams.remove("query");
        dailyParams.put("tsCode", "600519.SH");
        dailyParams.put("assetType", "stock");
        dailyParams.put("startDate", "20260101");
        dailyParams.put("endDate", "20260131");
        when(h.marketDataTools.getExchangeAssetDailyAdvanced(any(), any(), any(), any(), any()))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getExchangeAssetDaily",
                        Map.of("row_count", 0, "preview_rows", List.of())));
        h.execute("exchange_asset_daily", dailyParams, "adv_daily.csv");
        verify(h.marketDataTools).getExchangeAssetDailyAdvanced(
                any(), org.mockito.ArgumentMatchers.eq("stock"), any(), any(),
                org.mockito.ArgumentMatchers.eq("raw_ohlc"));
    }

    // ------------------------------------------------------------------
    // 参数形状校验
    // ------------------------------------------------------------------

    @Test
    void unknownCapabilityReturnsInvalidArgumentWithSuggestionsAndValidNames() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        JsonNode body = h.execute("stock_daly", Map.of("tsCode", "600519.SH"), "x.csv");
        BusinessDataEntryTestSupport.assertError(body, "INVALID_ARGUMENT");
        String message = body.path("error").path("message").asText();
        assertTrue(message.contains("未知能力"), message);
        assertTrue(message.contains("stock_daily"), message);
        assertTrue(message.contains("合法能力名"), message);
        assertTrue(body.path("error").path("details").path("valid_capabilities").isArray());
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void paramsMustBeObjectAndOnlyDeclaredKeysAllowed() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();

        JsonNode notMap = h.execute("stock_info", List.of("600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(notMap, "INVALID_ARGUMENT");

        JsonNode unknown = h.execute("stock_info", Map.of("tsCode", "600519.SH", "foo", "bar"), "x.json");
        BusinessDataEntryTestSupport.assertError(unknown, "INVALID_ARGUMENT");
        assertTrue(unknown.path("error").path("message").asText().contains("foo"));

        JsonNode missing = h.execute("stock_daily", Map.of("tsCode", "600519.SH"), "x.csv");
        BusinessDataEntryTestSupport.assertError(missing, "INVALID_ARGUMENT");
        assertTrue(missing.path("error").path("message").asText().contains("startDateStr"));
        assertTrue(missing.path("error").path("message").asText().contains("endDateStr"));

        JsonNode wrongType = h.execute("announcement_research_search",
                Map.of("queryText", "q", "topK", "abc"), "x.json");
        BusinessDataEntryTestSupport.assertError(wrongType, "INVALID_ARGUMENT");

        JsonNode wrongStringType = h.execute("stock_info", Map.of("tsCode", 600519), "x.json");
        BusinessDataEntryTestSupport.assertError(wrongStringType, "INVALID_ARGUMENT");
    }

    @Test
    void newlyRequiredParamsAreRejectedBeforeQuotaAndOriginalTool() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        Map<String, Map<String, Object>> partialParams = new LinkedHashMap<>();
        partialParams.put("exchange_asset_daily", Map.of("tsCode", "510300.SH", "assetType", "etf"));
        partialParams.put("off_exchange_asset_daily", Map.of("tsCode", "001186.OF"));
        partialParams.put("etf_adj", Map.of("tsCode", "510300.SH"));
        partialParams.put("listed_asset_share_size", Map.of("tsCode", "510300.SH"));
        partialParams.put("special_asset_daily", Map.of("tsCode", "113050.SH", "assetType", "cb"));
        partialParams.put("list_my_data", Map.of());
        partialParams.put("query_dataset", Map.of("sql", "SELECT 1"));
        Map<String, List<String>> expectedMissing = Map.of(
                "exchange_asset_daily", List.of("startDate", "endDate"),
                "off_exchange_asset_daily", List.of("startDate", "endDate"),
                "etf_adj", List.of("startDate", "endDate"),
                "listed_asset_share_size", List.of("startDate", "endDate"),
                "special_asset_daily", List.of("startDate", "endDate"),
                "list_my_data", List.of("query_type"),
                "query_dataset", List.of("dataset_ids"));

        for (Map.Entry<String, Map<String, Object>> entry : partialParams.entrySet()) {
            JsonNode body = h.execute(entry.getKey(), entry.getValue(), "out.csv");
            BusinessDataEntryTestSupport.assertError(body, "INVALID_ARGUMENT");
            JsonNode missingParams = body.path("error").path("details").path("missing_params");
            List<String> actual = new java.util.ArrayList<>();
            missingParams.forEach(node -> actual.add(node.asText()));
            assertEquals(expectedMissing.get(entry.getKey()), actual,
                    "能力 " + entry.getKey() + " 缺少必填参数的提示不正确");
        }
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
        verify(h.marketDataTools, never()).getEtfAdj(anyString(), anyString(), anyString());
        verify(h.marketDataTools, never()).getExchangeAssetDaily(anyString(), anyString(), anyString(), anyString(),
                anyString(), any(), any());
        verify(h.listMyDataTool, never()).listMyData(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString());
        verify(h.datasetQueryTools, never()).queryDataset(anyString(), anyString(), anyString());
    }

    @Test
    void outputFileNameValidationRejectsUnsafeNames() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));

        for (String bad : List.of("", "  ", "../a.csv", "/sandbox/workspace/a.csv",
                "sub/a.csv", "sub\\a.csv", ".hidden.csv", "secret.pem", "id_rsa.txt",
                "debug.log", "a b.csv", "a".repeat(121))) {
            JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), bad);
            BusinessDataEntryTestSupport.assertError(body, "INVALID_ARGUMENT");
        }
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());

        JsonNode ok = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "贵州茅台_信息.json");
        assertTrue(ok.path("ok").asBoolean(), ok.toString());
        verify(h.sandboxFileTools).writeWorkspaceFileBytes(
                org.mockito.ArgumentMatchers.eq("queryBusinessData"),
                org.mockito.ArgumentMatchers.eq("贵州茅台_信息.json"), any());
    }

    @Test
    void integerStringAcceptedForIntegerParams() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.searchTools.getUsMarketNews("", "", "", "", 10))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getUsMarketNews",
                        Map.of("items", List.of())));
        JsonNode body = h.execute("us_market_news", Map.of("limit", "10"), "news.csv");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        verify(h.searchTools).getUsMarketNews("", "", "", "", 10);
    }

    // ------------------------------------------------------------------
    // 错误透传与配额
    // ------------------------------------------------------------------

    @Test
    void businessFailureIsForwardedWithoutWritingFileOrReleasingQuota() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.errorEnvelope("getStockInfo",
                        "NO_DATA", "没有找到该证券", Map.of("ts_code", "600519.SH")));

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
        BusinessDataEntryTestSupport.assertError(body, "NO_DATA");
        assertEquals("没有找到该证券", body.path("error").path("message").asText());
        assertEquals("stock_info", body.path("error").path("details").path("capability").asText());
        assertEquals("600519.SH", body.path("error").path("details").path("ts_code").asText());
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
        verify(h.budgetStore, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void businessFailureWithUnexecutedErrorCodeStillDoesNotReleaseSecondaryQuota() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.errorEnvelope("getStockInfo",
                        "CAPABILITY_DISABLED", "能力暂不可用", Map.of()));

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
        BusinessDataEntryTestSupport.assertError(body, "CAPABILITY_DISABLED");
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
        verify(h.budgetStore, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void originalToolExceptionBecomesToolErrorWithoutStack() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenThrow(new IllegalStateException("连接串 jdbc:postgresql://secret"));

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_ERROR");
        assertFalse(body.path("error").path("message").asText().contains("jdbc"));
        assertFalse(body.toString().contains("Exception"));
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
    }

    @Test
    void successfulEnvelopeCarriesUnifiedFields() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH", "name", "贵州茅台")));

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "stock_info.json");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertEquals("queryBusinessData", body.path("tool").asText());
        JsonNode data = body.path("data");
        assertEquals("stock_info", data.path("capability").asText());
        assertEquals("/sandbox/workspace/stock_info.json", data.path("path").asText());
        assertEquals("json", data.path("format").asText());
        assertEquals(1, data.path("row_count").asInt());
        assertTrue(data.path("preview_rows").isNull());
        assertTrue(data.path("preview_text").asText().contains("600519.SH"));
        assertTrue(data.path("meta").isObject());
        assertTrue(body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 8192);
        verify(h.budgetStore).tryConsume(
                org.mockito.ArgumentMatchers.eq(BusinessDataEntryTestSupport.RUN_ID),
                org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.eq("getStockInfo"),
                org.mockito.ArgumentMatchers.eq("per-tool:run-bd-1:1:getStockInfo:tool-call-bd-1"),
                org.mockito.ArgumentMatchers.eq(50));
    }

    @Test
    void skipsQuotaConsumeWhenBudgetStoreAbsent() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));
        org.springframework.test.util.ReflectionTestUtils.setField(h.entry, "perToolCallBudgetStore", null);
        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void tryConsumeAlreadyCountedDoesNotReleaseOnFailure() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.budgetStore.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        h.stubWriteError("WORKSPACE_BUSY", "工作区忙");
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));
        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(body, "WORKSPACE_BUSY");
        verify(h.budgetStore, never()).release(anyString(), anyInt(), anyString(), anyString());
    }
}
