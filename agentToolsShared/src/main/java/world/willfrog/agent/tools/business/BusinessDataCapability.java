package world.willfrog.agent.tools.business;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 统一业务数据入口的二十六个能力定义：精简能力名、原工具名、参数表、
 * 结果形态与所属技能文档。参数名与原 {@code @Tool} 方法形参名保持一致。
 */
public enum BusinessDataCapability {

    STOCK_INFO("stock_info", "getStockInfo", "stock-index-market", ResultKind.JSON, null,
            false, false, false, List.of(req("tsCode"))),
    STOCK_DAILY("stock_daily", "getStockDaily", "stock-index-market", ResultKind.TABLE, "preview_rows",
            false, false, false, List.of(req("tsCode"), req("startDateStr"), req("endDateStr"), opt("includeColumns"))),
    STOCK_SW_INDUSTRY("stock_sw_industry", "getStockSwIndustryInfo", "stock-index-market", ResultKind.TABLE, "items",
            false, false, false, List.of(req("tsCode"))),
    STOCK_SEARCH("stock_search", "searchStock", "stock-index-market", ResultKind.TABLE, "items",
            false, false, false, List.of(req("keyword"))),
    INDEX_SEARCH("index_search", "searchIndex", "stock-index-market", ResultKind.TABLE, "items",
            false, false, false, List.of(req("keyword"), opt("mode"), optJson("advancedQuery"))),
    INDEX_INFO("index_info", "getIndexInfo", "stock-index-market", ResultKind.JSON, null,
            false, false, false, List.of(req("tsCode"))),
    INDEX_DAILY("index_daily", "getIndexDaily", "stock-index-market", ResultKind.TABLE, "preview_rows",
            false, false, false, List.of(req("tsCode"), req("startDateStr"), req("endDateStr"), opt("includeColumns"))),
    ASSET_SEARCH("asset_search", "searchAssetInfo", "stock-index-market", ResultKind.TABLE, "items",
            false, false, false, List.of(req("query"), opt("assetTypes"), opt("marketScope"), opt("mode"), optJson("advancedQuery"))),
    TRADING_DAYS_SUMMARY("trading_days_summary", "getTradingDaysSummary", "stock-index-market", ResultKind.JSON, null,
            false, false, false, List.of(req("startDate"), req("endDate"), opt("exchange"))),
    IS_TRADING_DAY("is_trading_day", "isTradingDay", "stock-index-market", ResultKind.JSON, null,
            false, false, false, List.of(req("date"), opt("exchange"))),
    MARKET_DB_QUERY("market_db_query", "queryMarketDb", "stock-index-market", ResultKind.TABLE, "rows",
            false, false, false, List.of(req("sql"), opt("product_tier"))),

    FUND_SEARCH("fund_search", "searchFund", "fund-share-adj", ResultKind.TABLE, "items",
            false, false, false, List.of(req("keyword"))),
    EXCHANGE_ASSET_DAILY("exchange_asset_daily", "getExchangeAssetDaily", "fund-share-adj", ResultKind.TABLE, "preview_rows",
            false, false, false, List.of(req("tsCode"), req("assetType"), req("startDate"), req("endDate"),
                    opt("priceMode"), opt("mode"), optJson("advancedQuery"))),
    OFF_EXCHANGE_ASSET_DAILY("off_exchange_asset_daily", "getOffExchangeAssetDaily", "fund-share-adj", ResultKind.TABLE, "preview_rows",
            false, false, false, List.of(req("tsCode"), req("startDate"), req("endDate"), opt("includeDataset"))),
    ETF_ADJ("etf_adj", "getEtfAdj", "fund-share-adj", ResultKind.TABLE, "preview_rows",
            false, true, false, List.of(req("tsCode"), req("startDate"), req("endDate"))),
    LISTED_ASSET_SHARE_SIZE("listed_asset_share_size", "getListedAssetShareSize", "fund-share-adj", ResultKind.TABLE, "preview_rows",
            false, false, false, List.of(req("tsCode"), req("startDate"), req("endDate"), opt("exchange"))),
    SPECIAL_ASSET_DAILY("special_asset_daily", "getSpecialAssetDaily", "fund-share-adj", ResultKind.TABLE, "preview_rows",
            false, false, false, List.of(req("tsCode"), req("assetType"), req("startDate"), req("endDate"))),

    FINANCIAL_REPORT("financial_report", "getFinancialReport", "financial-reports", ResultKind.TABLE, "items",
            false, false, false, List.of(req("tsCode"), req("reportType"), req("startPeriod"), req("endPeriod"))),

    ANNOUNCEMENT_RESEARCH_SEARCH("announcement_research_search", "ragSearch", "announcement-research-news", ResultKind.JSON, null,
            true, false, false, List.of(req("queryText"), opt("docType"), opt("tsCode"), opt("indName"), optInt("topK"))),
    LOAD_DOCUMENT("load_document", "loadDocument", "announcement-research-news", ResultKind.JSON, null,
            true, false, false, List.of(req("ossUrl"))),
    US_MARKET_NEWS("us_market_news", "getUsMarketNews", "announcement-research-news", ResultKind.TABLE, "items",
            false, false, false, List.of(opt("tickers"), opt("tags"), opt("startDate"), opt("endDate"), optInt("limit"))),

    RESOLVE_FINANCE_METHODS("resolve_finance_methods", "resolveFinanceMethods", "finance-methods", ResultKind.JSON, null,
            false, false, false, List.of(req("query"), opt("context"))),
    LOAD_TOOL_GUIDE("load_tool_guide", "loadToolGuide", "finance-methods", ResultKind.JSON, null,
            false, false, false, List.of(req("topic"))),

    LIST_MY_DATA("list_my_data", "listMyData", "data-assets-transfer", ResultKind.JSON, null,
            false, false, false, List.of(req("query_type"), opt("from_ts_code"), opt("grep"),
                    optInt("file_offset"), optInt("file_limit"), optInt("offset"), optInt("limit"),
                    opt("related_dataset_ids"))),
    QUERY_DATASET("query_dataset", "queryDataset", "data-assets-transfer", ResultKind.TABLE, "rows",
            false, false, false, List.of(req("sql"), req("dataset_ids"), opt("product_tier"))),
    PROMOTE_DATASET("promote_dataset", "promoteDatasetToPlatform", "data-assets-transfer", ResultKind.JSON, null,
            false, false, true, List.of(req("dataset_id"), req("name"), req("description")));

    /** 表格结果还是 JSON 结果。 */
    public enum ResultKind {
        TABLE,
        JSON
    }

    /** 参数类型。 */
    public enum ParamType {
        STRING,
        INTEGER,
        /** JSON 对象，也接受对象序列化后的字符串。 */
        JSON
    }

    /** 单个参数定义。 */
    public record ParamSpec(String name, boolean required, ParamType type) {
    }

    private static final String SKILL_ROOT = "/sandbox/skills/";
    private static final String SKILL_DOC_FILE = "/SKILL.md";

    private final String capability;
    private final String originalTool;
    private final String skillName;
    private final ResultKind resultKind;
    private final String rowArrayKey;
    private final boolean smartRetrievalGate;
    private final boolean adjFactorGate;
    private final boolean writeOperation;
    private final List<ParamSpec> params;

    BusinessDataCapability(String capability, String originalTool, String skillName,
                           ResultKind resultKind, String rowArrayKey,
                           boolean smartRetrievalGate, boolean adjFactorGate, boolean writeOperation,
                           List<ParamSpec> params) {
        this.capability = capability;
        this.originalTool = originalTool;
        this.skillName = skillName;
        this.resultKind = resultKind;
        this.rowArrayKey = rowArrayKey;
        this.smartRetrievalGate = smartRetrievalGate;
        this.adjFactorGate = adjFactorGate;
        this.writeOperation = writeOperation;
        this.params = List.copyOf(params);
    }

    public String capability() {
        return capability;
    }

    public String originalTool() {
        return originalTool;
    }

    public String skillName() {
        return skillName;
    }

    public String skillDocPath() {
        return SKILL_ROOT + skillName + SKILL_DOC_FILE;
    }

    public ResultKind resultKind() {
        return resultKind;
    }

    public boolean tableResult() {
        return resultKind == ResultKind.TABLE;
    }

    public String rowArrayKey() {
        return rowArrayKey;
    }

    public boolean smartRetrievalGate() {
        return smartRetrievalGate;
    }

    public boolean adjFactorGate() {
        return adjFactorGate;
    }

    public boolean writeOperation() {
        return writeOperation;
    }

    public List<ParamSpec> params() {
        return params;
    }

    public Optional<ParamSpec> param(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return params.stream().filter(spec -> spec.name().equals(name)).findFirst();
    }

    public List<String> paramNames() {
        return params.stream().map(ParamSpec::name).toList();
    }

    public Map<String, ParamType> paramTypes() {
        Map<String, ParamType> map = new LinkedHashMap<>();
        for (ParamSpec spec : params) {
            map.put(spec.name(), spec.type());
        }
        return map;
    }

    public static Optional<BusinessDataCapability> find(String capability) {
        if (capability == null) {
            return Optional.empty();
        }
        String normalized = capability.trim();
        for (BusinessDataCapability value : values()) {
            if (value.capability.equals(normalized)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    public static List<String> allCapabilityNames() {
        return Arrays.stream(values()).map(BusinessDataCapability::capability).toList();
    }

    /** 按编辑距离给出最多两个相近能力名，供未知能力的错误提示使用。 */
    public static List<String> suggestions(String unknown) {
        if (unknown == null || unknown.isBlank()) {
            return List.of();
        }
        String target = unknown.trim().toLowerCase();
        List<Map.Entry<String, Integer>> scored = new ArrayList<>();
        for (BusinessDataCapability value : values()) {
            int distance = levenshtein(target, value.capability);
            if (value.capability.startsWith(target) || value.capability.contains(target)
                    || target.contains(value.capability)) {
                distance = Math.min(distance, 1);
            }
            scored.add(Map.entry(value.capability, distance));
        }
        scored.sort(Comparator.comparingInt(Map.Entry::getValue));
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : scored) {
            if (result.size() >= 2) {
                break;
            }
            result.add(entry.getKey());
        }
        return result;
    }

    private static ParamSpec req(String name) {
        return new ParamSpec(name, true, ParamType.STRING);
    }

    private static ParamSpec opt(String name) {
        return new ParamSpec(name, false, ParamType.STRING);
    }

    private static ParamSpec optJson(String name) {
        return new ParamSpec(name, false, ParamType.JSON);
    }

    private static ParamSpec reqInt(String name) {
        return new ParamSpec(name, true, ParamType.INTEGER);
    }

    private static ParamSpec optInt(String name) {
        return new ParamSpec(name, false, ParamType.INTEGER);
    }

    private static int levenshtein(String left, String right) {
        int[][] dp = new int[left.length() + 1][right.length() + 1];
        for (int i = 0; i <= left.length(); i++) {
            dp[i][0] = i;
        }
        for (int j = 0; j <= right.length(); j++) {
            dp[0][j] = j;
        }
        for (int i = 1; i <= left.length(); i++) {
            for (int j = 1; j <= right.length(); j++) {
                int cost = left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1;
                dp[i][j] = Math.min(Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost);
            }
        }
        return dp[left.length()][right.length()];
    }
}
