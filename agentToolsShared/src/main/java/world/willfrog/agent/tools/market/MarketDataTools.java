package world.willfrog.agent.tools.market;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.util.JsonFormat;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.dataset.DatasetManifest;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.agent.tools.market.advanced.AdvancedSearchCondition;
import world.willfrog.agent.tools.market.advanced.AdvancedSearchDatasetWriter;
import world.willfrog.agent.tools.market.advanced.AdvancedSearchEngine;
import world.willfrog.agent.tools.market.advanced.AdvancedSearchException;
import world.willfrog.agent.tools.market.advanced.AdvancedSearchRequest;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CryptoDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.FxDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeIndexCalendarService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMemberItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersResponse;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer;
import world.willfrog.alphafrogmicro.domestic.idl.*;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 金融数据工具集，暴露给 agent 的底层金融数据查询能力。
 *
 * <p>覆盖股票、ETF、指数、场外基金四大资产类型的查询，包括：
 * 基础信息查询、日线数据查询、关键词搜索、财务报表查询、ETF 复权因子/份额规模查询等。
 * 所有工具通过 Dubbo 调用内部微服务（domesticStockService / domesticFundService /
 * domesticIndexService / domesticListedAssetService），返回统一格式的 JSON 响应。</p>
 *
 * <p>核心设计模式：</p>
 * <ul>
 *   <li><b>批量查询</b>：支持 {@code |} 分隔或 JSON 数组形式的批量参数，通过
 *       {@link CompletableFuture} 并发执行多个单条查询，显著降低多资产场景的总耗时；</li>
 *   <li><b>并行限制</b>：批量查询由本类内部按现有拆批逻辑拆开，超过 {@code maxItems}
 *       会返回 {@code BATCH_LIMIT_EXCEEDED}，防止一次请求过大；</li>
 *   <li><b>Dataset 产物</b>：日线/财务等大数据量查询结果通过 {@link DatasetWriter} 写入持久化存储，
 *       获得 {@code dataset_id}，后续 todo 通过 {@link DatasetRegistry} 复用，避免重复查询；</li>
 *   <li><b>统一响应格式</b>：所有工具返回 {@code {ok, tool, data, error}} 结构的 JSON，
 *       便于 LangchainTodoNodeExecutor 统一解析和错误处理。</li>
 * </ul>
 *
 * <p>讲解要点见
 * {@code agent-working-docs/code-review/phase2/agent-run-overall/tool-routing-interview-points.md}。</p>
 */
@Slf4j
@Component
public class MarketDataTools {

    /** 不超过该行数时，工具结果带上全部数据行，并写入工作区表格。 */
    public static final int DAILY_FULL_BODY_ROW_LIMIT = 100;
    /** 超过 {@link #DAILY_FULL_BODY_ROW_LIMIT} 行时，{@code preview_rows} 只保留这么多真实样本行。 */
    public static final int DAILY_PREVIEW_ROW_LIMIT = 10;

    private static final DateTimeFormatter BASIC_DATE_FORMATTER = DateTimeFormatter.BASIC_ISO_DATE;
    private static final List<String> DAILY_DATASET_HEADERS = List.of(
            "ts_code", "trade_date", "open", "high", "low", "close",
            "pre_close", "change", "pct_chg", "vol", "amount"
    );
    // 指标库扩充：getStockDaily 可选列（默认不返回，includeColumns 显式传入才带）
    private static final List<String> STOCK_DAILY_OPTIONAL_COLUMNS = List.of("adj_factor", "valuation", "share_turnover");
    // 指标库扩充：getIndexDaily 可选列（值来自指数每日指标表，服务层按交易日拼入）
    private static final List<String> INDEX_DAILY_OPTIONAL_COLUMNS = List.of("pe_ttm", "pb");
    private static final ZoneId ZONE_NEW_YORK = ZoneId.of("America/New_York");
    private static final ZoneId ZONE_UTC = ZoneId.of("UTC");
    private static final List<String> US_STOCK_DAILY_HEADERS = List.of(
            "ts_code", "trade_date", "open", "high", "low", "close", "vol",
            "adj_close", "div_cash", "split_factor");
    private static final List<String> FX_DAILY_HEADERS = List.of(
            "ts_code", "trade_date", "open", "high", "low", "close");
    private static final List<String> CRYPTO_DAILY_HEADERS = List.of(
            "ts_code", "trade_date", "open", "high", "low", "close", "volume");
    private static final List<String> US_STOCK_INCLUDE_COLUMNS = List.of("div_cash", "split_factor");

    /**
     * Dubbo 引用的股票服务，提供股票基础信息、日线、财务数据查询。
     */
    @Autowired
    @Qualifier("marketDomesticStockService")
    private DomesticStockService domesticStockService;

    /** 基金服务，提供场外基金搜索、净值序列、ETF 份额规模查询。 */
    @Autowired
    @Qualifier("marketDomesticFundService")
    private DomesticFundService domesticFundService;

    /** 指数服务，提供指数基础信息、日线和成分权重查询。 */
    @Autowired
    @Qualifier("marketDomesticIndexService")
    private DomesticIndexService domesticIndexService;

    /** 场内资产服务，提供 ETF/股票/指数的统一日线查询、搜索、复权因子查询（含 MeiliSearch 索引）。 */
    @Autowired
    @Qualifier("marketDomesticListedAssetService")
    private DomesticListedAssetService domesticListedAssetService;

    /**
     * Dataset 写入器：将大体积查询结果（日线、财务数据等）写入持久化存储，生成 dataset_id。
     * 通过 {@code dataset_id} 可以在后续 todo 中复用，避免对同一数据重复查询。
     */
    private final DatasetWriter datasetWriter;

    /**
     * Dataset 注册表：管理已写入 dataset 的元信息（kind、tsCode、日期范围、headers、datasetId），
     * 支持 {@link #findReusable} 查询是否存在可复用的 dataset。
     */
    private final DatasetRegistry datasetRegistry;

    /** Phase 1 manifest 写侧：batch 成功项上方生成逻辑 dataset_id。 */
    private final ManifestWriter manifestWriter;

    /**
     * B 块专用：是否在 batch 日线结果上 emit manifest 顶层 dataset_id。
     * A 块 {@link ManifestWriter} 只看 {@code agent.tools.market-data.dataset.enabled}。
     */
    @Value("${agent.tools.market-data.batch.emit-manifest:false}")
    private boolean emitManifest;

    /** Nacos 热加载配置读取器，用于动态获取并行查询限制（maxParallelSearchQueries / maxParallelDailyQueries）。 */
    private final AgentLlmLocalConfigLoader localConfigLoader;

    /** 基础配置（classpath / application.yml），作为热加载配置的 fallback。 */
    private final AgentLlmProperties llmProperties;

    /** JSON 序列化器，用于工具返回值的 JSON 编码和批量结果解析。 */
    private final ObjectMapper objectMapper;

    @Autowired
    private MarketDataPromptPolicy promptPolicy;

    /**
     * 当前运行的数据集登记表。取数结果在同一层附带运行内编号 {@code agent_run_dataset_id}；
     * 取不到编号时省略该字段，不让取数工具失败。
     */
    @Autowired(required = false)
    private AgentRunDatasetRegistry agentRunDatasetRegistry;

    /** 申万行业成分查询引用（场内指数日历服务），用于 getStockSwIndustryInfo 及 advanced 行业成分日线拉取。 */
    private final OnExchangeIndexCalendarService indexCalendarService;

    @Autowired(required = false)
    @Qualifier("marketOnExchangeAssetCoreService")
    private OnExchangeAssetCoreService onExchangeAssetCoreService;

    @Autowired(required = false)
    @Qualifier("marketOffExchangeAssetService")
    private OffExchangeAssetService offExchangeAssetService;

    public MarketDataTools(DatasetWriter datasetWriter,
                           DatasetRegistry datasetRegistry,
                           ManifestWriter manifestWriter,
                           AgentLlmLocalConfigLoader localConfigLoader,
                           AgentLlmProperties llmProperties,
                           ObjectMapper objectMapper) {
        this(datasetWriter, datasetRegistry, manifestWriter, localConfigLoader, llmProperties, objectMapper, null);
    }

    @Autowired
    public MarketDataTools(DatasetWriter datasetWriter,
                           DatasetRegistry datasetRegistry,
                           ManifestWriter manifestWriter,
                           AgentLlmLocalConfigLoader localConfigLoader,
                           AgentLlmProperties llmProperties,
                           ObjectMapper objectMapper,
                           OnExchangeIndexCalendarService indexCalendarService) {
        this.datasetWriter = datasetWriter;
        this.datasetRegistry = datasetRegistry;
        this.manifestWriter = manifestWriter;
        this.localConfigLoader = localConfigLoader;
        this.llmProperties = llmProperties;
        this.objectMapper = objectMapper;
        this.indexCalendarService = indexCalendarService;
    }

    @Tool
    public String getStockInfo(String tsCode) {
        int maxItems = resolveMaxParallelSearchQueries();
        List<String> tsCodes = parseBatchValues(tsCode);
        String limitError = batchLimitFailureIfExceeded("getStockInfo", "tsCode", tsCodes, maxItems);
        if (limitError != null) {
            return limitError;
        }
        if (tsCodes.size() > 1) {
            return batchSearch("getStockInfo", tsCodes, this::getStockInfoSingle);
        }
        String single = tsCodes.isEmpty() ? tsCode : tsCodes.get(0);
        return getStockInfoSingle(single);
    }

    private String getStockInfoSingle(String tsCode) {
        try {
            DomesticStockInfoByTsCodeRequest request = DomesticStockInfoByTsCodeRequest.newBuilder()
                    .setTsCode(nvl(tsCode))
                    .build();
            DomesticStockInfoByTsCodeResponse response = domesticStockService.getStockInfoByTsCode(request);
            if (!response.hasItem()) {
                return fail("getStockInfo", "ASSET_NOT_FOUND",
                        policy("marketAssetNotFound", Map.of("tsCode", nvl(tsCode))),
                        Map.of("ts_code", nvl(tsCode)));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ts_code", nvl(tsCode));
            putReadableProtoItem(data, response.getItem());
            return ok("getStockInfo", data);
        } catch (ModelSendBlockedException blocked) {
            // try 内会读取市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail("getStockInfo", "TOOL_ERROR", policy("marketQueryFailure"),
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    @Tool
    public String getStockSwIndustryInfo(String tsCode) {
        if (indexCalendarService == null) {
            return serviceUnavailable("getStockSwIndustryInfo", "OnExchangeIndexCalendarService is not available");
        }
        int maxItems = resolveMaxParallelSearchQueries();
        List<String> tsCodes = parseBatchValues(tsCode);
        String limitError = batchLimitFailureIfExceeded("getStockSwIndustryInfo", "tsCode", tsCodes, maxItems);
        if (limitError != null) {
            return limitError;
        }
        if (tsCodes.size() > 1) {
            return batchSearch("getStockSwIndustryInfo", tsCodes, this::getStockSwIndustryInfoSingle);
        }
        String single = tsCodes.isEmpty() ? tsCode : tsCodes.get(0);
        return getStockSwIndustryInfoSingle(single);
    }

    private String getStockSwIndustryInfoSingle(String tsCode) {
        String normalizedTsCode = nvl(tsCode).trim();
        try {
            SwIndustryMembersResponse response = indexCalendarService.getSwIndustryMembers(
                    SwIndustryMembersRequest.newBuilder().setTsCode(normalizedTsCode).build());
            List<Map<String, Object>> items = new ArrayList<>();
            for (SwIndustryMemberItem member : response.getItemsList()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("l1_code", member.getL1Code());
                row.put("l1_name", member.getL1Name());
                row.put("l2_code", member.getL2Code());
                row.put("l2_name", member.getL2Name());
                row.put("l3_code", member.getL3Code());
                row.put("l3_name", member.getL3Name());
                // 纳入/剔除日期在数据库里可空，proto 用 optional 表达；没有值时保持 null，不写成 0
                row.put("in_date", member.hasInDate() ? member.getInDate() : null);
                row.put("out_date", member.hasOutDate() ? member.getOutDate() : null);
                row.put("is_new", member.getIsNew());
                items.add(row);
            }
            return ok("getStockSwIndustryInfo", Map.of(
                    "ts_code", normalizedTsCode,
                    "count", items.size(),
                    "items", items
            ));
        } catch (Exception e) {
            return fail("getStockSwIndustryInfo", "TOOL_ERROR", policy("marketIndustryQueryFailure"),
                    Map.of("ts_code", normalizedTsCode, "message", nvl(e.getMessage())));
        }
    }

    /**
     * 查询股票区间日线数据。
     *
     * <p>支持单代码或多代码批量查询（{@code |} 分隔 / JSON 数组）。
     * 大结果会写入 dataset 并返回 {@code dataset_id}，供后续 executePython 等 todo 复用，
     * 避免重复拉取相同数据。</p>
     */
    @Tool
    public String getStockDaily(String tsCode, String startDateStr, String endDateStr, String includeColumns) {
        int maxItems = resolveMaxParallelDailyQueries();
        List<String> tsCodes = parseBatchValues(tsCode);
        String limitError = batchLimitFailureIfExceeded("getStockDaily", "tsCode", tsCodes, maxItems);
        if (limitError != null) {
            return limitError;
        }
        List<String> optionalColumns = parseOptionalColumns(includeColumns, STOCK_DAILY_OPTIONAL_COLUMNS);
        if (optionalColumns == null) {
            return fail("getStockDaily", "INVALID_ARGUMENT",
                    policy("marketStockOptionalColumnsAdvice"),
                    Map.of("includeColumns", nvl(includeColumns), "allowed", STOCK_DAILY_OPTIONAL_COLUMNS));
        }
        if (tsCodes.size() > 1) {
            return batchGetDaily("getStockDaily", tsCodes, startDateStr, endDateStr, true, optionalColumns);
        }
        String singleTsCode = tsCodes.isEmpty() ? tsCode : tsCodes.get(0);
        return getStockDailySingle(singleTsCode, startDateStr, endDateStr, optionalColumns);
    }

    // 解析可选列参数：空/空白 → 空列表（默认行为）；非法列名 → null（调用方按白名单返回错误）。
    // 输出按 allowed 的固定顺序去重，保证数据集表头稳定。
    private List<String> parseOptionalColumns(String includeColumns, List<String> allowed) {
        String normalized = nvl(includeColumns).trim();
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<String> requested = Arrays.stream(normalized.split("[,|]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (requested.stream().anyMatch(c -> !allowed.contains(c))) {
            return null;
        }
        return allowed.stream().filter(requested::contains).toList();
    }

    private String getStockDailySingle(String tsCode, String startDateStr, String endDateStr, List<String> optionalColumns) {
        String normalizedTsCode = nvl(tsCode).trim();
        String normalizedStart = compactDate(startDateStr);
        String normalizedEnd = compactDate(endDateStr);
        long startDate = convertToMsTimestamp(normalizedStart);
        long endDate = convertToMsTimestamp(normalizedEnd);
        if (startDate <= 0 || endDate <= 0) {
            return fail("getStockDaily", "INVALID_ARGUMENT", policy("marketDateFormatAdvice"), Map.of(
                    "ts_code", normalizedTsCode,
                    "start_date", normalizedStart,
                    "end_date", normalizedEnd
            ));
        }

        List<String> headers = new ArrayList<>(DAILY_DATASET_HEADERS);
        headers.addAll(optionalColumns);
        try {
            if (datasetWriter.isEnabled() && datasetRegistry.isEnabled()) {
                return datasetRegistry.findReusable("stock_daily", normalizedTsCode, normalizedStart, normalizedEnd, headers)
                        .map(meta -> ok("getStockDaily", datasetDataFromMeta(
                                normalizedTsCode, normalizedStart, normalizedEnd, headers, meta)))
                        .orElseGet(() -> fetchStockDaily(normalizedTsCode, normalizedStart, normalizedEnd, headers, optionalColumns));
            }
            return fetchStockDaily(normalizedTsCode, normalizedStart, normalizedEnd, headers, optionalColumns);
        } catch (ModelSendBlockedException blocked) {
            // fetchStockDaily 内会读取市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail("getStockDaily", "TOOL_ERROR", policy("marketQueryFailure"),
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    @Tool
    public String searchStock(String keyword) {
        int maxItems = resolveMaxParallelSearchQueries();
        List<String> queries = parseBatchValues(keyword);
        String limitError = batchLimitFailureIfExceeded("searchStock", "keyword", queries, maxItems);
        if (limitError != null) {
            return limitError;
        }
        if (queries.size() > 1) {
            return batchSearch("searchStock", queries, this::searchStockSingle);
        }
        String single = queries.isEmpty() ? keyword : queries.get(0);
        return searchStockSingle(single);
    }

    private String searchStockSingle(String keyword) {
        try {
            DomesticStockSearchRequest request = DomesticStockSearchRequest.newBuilder()
                    .setQuery(nvl(keyword))
                    .build();
            DomesticStockSearchResponse response = domesticStockService.searchStock(request);
            if (response.getItemsCount() <= 0) {
                return fail("searchStock", "NO_DATA", "No stocks found for keyword", Map.of("keyword", nvl(keyword)));
            }
            List<Map<String, Object>> items = new ArrayList<>();
            response.getItemsList().stream().limit(20).forEach(item -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ts_code", item.getTsCode());
                row.put("name", item.getName());
                row.put("industry", item.getIndustry());
                items.add(row);
            });
            return ok("searchStock", Map.of(
                    "query", nvl(keyword),
                    "count", response.getItemsCount(),
                    "items", items
            ));
        } catch (Exception e) {
            return fail("searchStock", "TOOL_ERROR", "Error searching stock", Map.of("message", nvl(e.getMessage())));
        }
    }

    @Tool
    public String searchFund(String keyword) {
        int maxItems = resolveMaxParallelSearchQueries();
        List<String> queries = parseBatchValues(keyword);
        String limitError = batchLimitFailureIfExceeded("searchFund", "keyword", queries, maxItems);
        if (limitError != null) {
            return limitError;
        }
        if (queries.size() > 1) {
            return batchSearch("searchFund", queries, this::searchFundSingle);
        }
        String single = queries.isEmpty() ? keyword : queries.get(0);
        return searchFundSingle(single);
    }

    private String searchFundSingle(String keyword) {
        try {
            DomesticFundSearchRequest request = DomesticFundSearchRequest.newBuilder()
                    .setQuery(nvl(keyword))
                    .build();
            DomesticFundSearchResponse response = domesticFundService.searchDomesticFundInfo(request);
            if (response.getItemsCount() <= 0) {
                return fail("searchFund", "NO_DATA", "No funds found for keyword", Map.of("keyword", nvl(keyword)));
            }
            List<Map<String, Object>> items = new ArrayList<>();
            response.getItemsList().stream().limit(20).forEach(item -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ts_code", item.getTsCode());
                row.put("name", item.getName());
                items.add(row);
            });
            return ok("searchFund", Map.of(
                    "query", nvl(keyword),
                    "count", response.getItemsCount(),
                    "items", items
            ));
        } catch (Exception e) {
            return fail("searchFund", "TOOL_ERROR", "Error searching fund", Map.of("message", nvl(e.getMessage())));
        }
    }

    @Tool
    public String getIndexInfo(String tsCode) {
        int maxItems = resolveMaxParallelSearchQueries();
        List<String> tsCodes = parseBatchValues(tsCode);
        String limitError = batchLimitFailureIfExceeded("getIndexInfo", "tsCode", tsCodes, maxItems);
        if (limitError != null) {
            return limitError;
        }
        if (tsCodes.size() > 1) {
            return batchSearch("getIndexInfo", tsCodes, this::getIndexInfoSingle);
        }
        String single = tsCodes.isEmpty() ? tsCode : tsCodes.get(0);
        return getIndexInfoSingle(single);
    }

    private String getIndexInfoSingle(String tsCode) {
        try {
            DomesticIndexInfoByTsCodeRequest request = DomesticIndexInfoByTsCodeRequest.newBuilder()
                    .setTsCode(nvl(tsCode))
                    .build();
            DomesticIndexInfoByTsCodeResponse response = domesticIndexService.getDomesticIndexInfoByTsCode(request);
            if (!response.hasItem()) {
                return fail("getIndexInfo", "ASSET_NOT_FOUND",
                        policy("marketAssetNotFound", Map.of("tsCode", nvl(tsCode))),
                        Map.of("ts_code", nvl(tsCode)));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ts_code", nvl(tsCode));
            putReadableProtoItem(data, response.getItem());
            return ok("getIndexInfo", data);
        } catch (ModelSendBlockedException blocked) {
            // try 内会读取市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail("getIndexInfo", "TOOL_ERROR", policy("marketQueryFailure"),
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    /**
     * 查询指数区间日线数据。
     *
     * <p>支持单代码或多代码批量查询（{@code |} 分隔 / JSON 数组）。
     * 与 {@link #getStockDaily} 类似，大结果写入 dataset 并返回 {@code dataset_id}。</p>
     */
    @Tool
    public String getIndexDaily(String tsCode, String startDateStr, String endDateStr, String includeColumns) {
        int maxItems = resolveMaxParallelDailyQueries();
        List<String> tsCodes = parseBatchValues(tsCode);
        String limitError = batchLimitFailureIfExceeded("getIndexDaily", "tsCode", tsCodes, maxItems);
        if (limitError != null) {
            return limitError;
        }
        List<String> optionalColumns = parseOptionalColumns(includeColumns, INDEX_DAILY_OPTIONAL_COLUMNS);
        if (optionalColumns == null) {
            return fail("getIndexDaily", "INVALID_ARGUMENT",
                    policy("marketIndexOptionalColumnsAdvice"),
                    Map.of("includeColumns", nvl(includeColumns), "allowed", INDEX_DAILY_OPTIONAL_COLUMNS));
        }
        if (tsCodes.size() > 1) {
            return batchGetDaily("getIndexDaily", tsCodes, startDateStr, endDateStr, false, optionalColumns);
        }
        String singleTsCode = tsCodes.isEmpty() ? tsCode : tsCodes.get(0);
        return getIndexDailySingle(singleTsCode, startDateStr, endDateStr, optionalColumns);
    }

    private String getIndexDailySingle(String tsCode, String startDateStr, String endDateStr, List<String> optionalColumns) {
        String normalizedTsCode = nvl(tsCode).trim();
        String normalizedStart = compactDate(startDateStr);
        String normalizedEnd = compactDate(endDateStr);
        long startDate = convertToMsTimestamp(normalizedStart);
        long endDate = convertToMsTimestamp(normalizedEnd);
        if (startDate <= 0 || endDate <= 0) {
            return fail("getIndexDaily", "INVALID_ARGUMENT", policy("marketDateFormatAdvice"), Map.of(
                    "ts_code", normalizedTsCode,
                    "start_date", normalizedStart,
                    "end_date", normalizedEnd
            ));
        }

        List<String> headers = new ArrayList<>(DAILY_DATASET_HEADERS);
        headers.addAll(optionalColumns);
        try {
            if (datasetWriter.isEnabled() && datasetRegistry.isEnabled()) {
                return datasetRegistry.findReusable("index_daily", normalizedTsCode, normalizedStart, normalizedEnd, headers)
                        .map(meta -> ok("getIndexDaily", datasetDataFromMeta(
                                normalizedTsCode, normalizedStart, normalizedEnd, headers, meta)))
                        .orElseGet(() -> fetchIndexDaily(normalizedTsCode, normalizedStart, normalizedEnd, headers, optionalColumns));
            }
            return fetchIndexDaily(normalizedTsCode, normalizedStart, normalizedEnd, headers, optionalColumns);
        } catch (ModelSendBlockedException blocked) {
            // fetchIndexDaily 内会读取市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail("getIndexDaily", "TOOL_ERROR", "Error fetching index daily data", Map.of("message", nvl(e.getMessage())));
        }
    }

    @Tool
    public String searchIndex(String keyword, String mode, String advancedQuery) {
        if (isAdvancedMode(mode)) {
            Map<String, Object> params = buildAdvancedParams(mode, advancedQuery);
            return searchIndexAdvanced(params);
        }
        int maxItems = resolveMaxParallelSearchQueries();
        List<String> queries = parseBatchValues(keyword);
        String limitError = batchLimitFailureIfExceeded("searchIndex", "keyword", queries, maxItems);
        if (limitError != null) {
            return limitError;
        }
        if (queries.size() > 1) {
            return batchSearch("searchIndex", queries, this::searchIndexSingle);
        }
        String single = queries.isEmpty() ? keyword : queries.get(0);
        return searchIndexSingle(single);
    }

    private String searchIndexSingle(String keyword) {
        try {
            DomesticIndexSearchRequest request = DomesticIndexSearchRequest.newBuilder()
                    .setQuery(nvl(keyword))
                    .build();
            DomesticIndexSearchResponse response = domesticIndexService.searchDomesticIndex(request);
            if (response.getItemsCount() <= 0) {
                return fail("searchIndex", "NO_DATA", "No index found for keyword", Map.of("keyword", nvl(keyword)));
            }
            List<Map<String, Object>> items = new ArrayList<>();
            response.getItemsList().stream().limit(20).forEach(item -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ts_code", item.getTsCode());
                row.put("name", item.getName());
                row.put("full_name", item.getFullname());
                row.put("market", item.getMarket());
                row.put("has_daily", item.getHasDaily());
                items.add(row);
            });
            return ok("searchIndex", Map.of(
                    "query", nvl(keyword),
                    "count", response.getItemsCount(),
                    "returned", items.size(),
                    "items", items
            ));
        } catch (Exception e) {
            return fail("searchIndex", "TOOL_ERROR", "Error searching index", Map.of("message", nvl(e.getMessage())));
        }
    }

    public String searchIndexAdvanced(Map<String, Object> params) {
        return executeAdvancedSearch("searchIndex", params);
    }

    /**
     * 统一搜索股票/ETF/指数/场外基金基本信息。
     *
     * <p>通过 assetTypes 参数控制搜索范围，未指定时默认覆盖全部四类资产。
     * 不同资产类型会并发查询对应 Dubbo 服务，最后合并为统一结果列表。</p>
     */
    @Tool
    public String searchAssetInfo(String query, String assetTypes, String marketScope, String mode, String advancedQuery) {
        if (isAdvancedMode(mode)) {
            Map<String, Object> params = buildAdvancedParams(mode, advancedQuery);
            return searchAssetInfoAdvanced(params);
        }
        String scopeError = validateMarketScope(marketScope);
        if (scopeError != null) {
            return scopeError;
        }
        String scope = normalizeMarketScope(marketScope);
        LinkedHashSet<String> types = parseAssetTypes(assetTypes);
        int maxItems = resolveMaxParallelSearchQueries();
        List<String> queries = parseBatchValues(query);
        String limitError = batchLimitFailureIfExceeded("searchAssetInfo", "query", queries, maxItems);
        if (limitError != null) {
            return limitError;
        }
        if (queries.size() > 1) {
            return batchSearch("searchAssetInfo", queries, q -> searchAssetInfoSingle(q, types, scope));
        }
        String single = queries.isEmpty() ? query : queries.get(0);
        return searchAssetInfoSingle(single, types, scope);
    }

    public String searchAssetInfoAdvanced(Map<String, Object> params) {
        return executeAdvancedSearch("searchAssetInfo", params);
    }

    private String searchAssetInfoSingle(String query, LinkedHashSet<String> types, String scope) {
        List<Map<String, Object>> items = new ArrayList<>();
        List<Map<String, Object>> partialErrors = new ArrayList<>();
        boolean searchedUsStockViaStockType = false;
        for (String type : types) {
            switch (type) {
                case "stock" -> {
                    if (includesCnMarket(scope)) {
                        mergeSearchItems(items, partialErrors, query, "stock", searchStockSingle(query));
                    }
                    if (includesUsMarket(scope)) {
                        mergeSearchItems(items, partialErrors, query, "stock", searchUsStockSingle(query));
                        searchedUsStockViaStockType = true;
                    }
                }
                case "us_stock" -> {
                    if (includesUsMarket(scope) && !searchedUsStockViaStockType) {
                        mergeSearchItems(items, partialErrors, query, "us_stock", searchUsStockSingle(query));
                    }
                }
                case "index" -> {
                    if (includesCnMarket(scope)) {
                        mergeSearchItems(items, partialErrors, query, "index", searchIndexSingle(query));
                    }
                }
                case "off_exchange_fund" -> {
                    if (includesCnMarket(scope)) {
                        mergeSearchItems(items, partialErrors, query, "off_exchange_fund", searchFundSingle(query));
                    }
                }
                case "us_fund" -> {
                    if (includesUsMarket(scope)) {
                        mergeSearchItems(items, partialErrors, query, "us_fund", searchUsFundSingle(query));
                    } else {
                        partialErrors.add(Map.of(
                                "asset_type", type,
                                "query", nvl(query),
                                "code", "INVALID_ARGUMENT",
                                "message", "us_fund requires marketScope=us or all"
                        ));
                    }
                }
                case "etf" -> {
                    if (includesCnMarket(scope)) {
                        mergeSearchItems(items, partialErrors, query, "etf", searchListedAssetEtfSingle(query));
                    }
                }
                case "fx", "crypto" -> partialErrors.add(Map.of(
                        "asset_type", type,
                        "query", nvl(query),
                        "code", "INVALID_ARGUMENT",
                        "message", "Keyword search is not supported for assetType=" + type
                ));
                default -> partialErrors.add(Map.of(
                        "asset_type", type,
                        "query", nvl(query),
                        "code", "INVALID_ARGUMENT",
                        "message", "Unsupported asset type"
                ));
            }
        }
        if (items.isEmpty() && !partialErrors.isEmpty()) {
            boolean allUnavailable = partialErrors.stream()
                    .allMatch(err -> "SERVICE_UNAVAILABLE".equals(String.valueOf(err.get("code"))));
            if (allUnavailable) {
                return serviceUnavailable("searchAssetInfo", "DomesticListedAssetService (A5) is not available yet");
            }
            boolean allInvalidArgument = partialErrors.stream()
                    .allMatch(err -> "INVALID_ARGUMENT".equals(String.valueOf(err.get("code"))));
            if (allInvalidArgument) {
                return fail("searchAssetInfo", "INVALID_ARGUMENT",
                        String.valueOf(partialErrors.get(0).get("message")),
                        Map.of("query", nvl(query), "asset_types", new ArrayList<>(types), "partial_errors", partialErrors));
            }
        }
        if (items.isEmpty()) {
            return fail("searchAssetInfo", "NO_DATA", "No assets found for query", Map.of(
                    "query", nvl(query),
                    "asset_types", new ArrayList<>(types)
            ));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", nvl(query));
        data.put("asset_types", new ArrayList<>(types));
        data.put("market_scope", reportMarketScope(scope));
        data.put("count", items.size());
        data.put("items", items);
        if (!partialErrors.isEmpty()) {
            data.put("partial_errors", partialErrors);
        }
        return ok("searchAssetInfo", data);
    }

    @Tool
    /**
     * 查询场内资产日线（股票/ETF/指数），统一入口方法。
     *
     * <p>根据 assetType 分发到不同实现：</p>
     * <ul>
     *   <li>stock → 委托 {@link #getStockDaily}（走 domesticStockService）；</li>
     *   <li>index → 委托 {@link #getIndexDaily}（走 domesticIndexService）；</li>
     *   <li>etf → 走 domesticListedAssetService，支持批量并发、复权因子补充、dataset 产物。</li>
     * </ul>
     */
    public String getExchangeAssetDaily(String tsCode, String assetType, String startDate, String endDate, String priceMode, String mode, String advancedQuery) {
        if (isAdvancedMode(mode)) {
            Map<String, Object> params = buildAdvancedParams(mode, advancedQuery);
            return getExchangeAssetDailyAdvanced(params, assetType, startDate, endDate, priceMode);
        }
        String type = normalizeAssetType(assetType);
        if (type.isBlank()) {
            return fail("getExchangeAssetDaily", "INVALID_ARGUMENT",
                    "assetType is required: stock|etf|index|us_stock|fx|crypto",
                    Map.of("assetType", nvl(assetType)));
        }
        String priceModeValue = nvl(priceMode).trim().toLowerCase();
        boolean usStock = "us_stock".equals(type);
        boolean fxOrCrypto = "fx".equals(type) || "crypto".equals(type);
        if (usStock) {
            if (!priceModeValue.isBlank() && !"raw_ohlc".equals(priceModeValue) && !"adjusted".equals(priceModeValue)) {
                return fail("getExchangeAssetDaily", "INVALID_ARGUMENT",
                        "us_stock priceMode must be empty, raw_ohlc, or adjusted",
                        Map.of("priceMode", nvl(priceMode)));
            }
        } else if (!priceModeValue.isBlank() && !"raw_ohlc".equals(priceModeValue)) {
            return fail("getExchangeAssetDaily", "INVALID_ARGUMENT", "Only priceMode=raw_ohlc is supported in v1",
                    Map.of("priceMode", nvl(priceMode)));
        }
        if ("etf".equals(type)) {
            int maxItems = resolveMaxParallelDailyQueries();
            List<String> tsCodes = parseBatchValues(tsCode);
            String limitError = batchLimitFailureIfExceeded("getExchangeAssetDaily", "tsCode", tsCodes, maxItems);
            if (limitError != null) {
                return limitError;
            }
            if (tsCodes.size() > 1) {
                return batchGetListedAssetDaily("getExchangeAssetDaily", tsCodes, startDate, endDate);
            }
            String singleTsCode = tsCodes.isEmpty() ? tsCode : tsCodes.get(0);
            return fetchListedAssetDailySingle(singleTsCode, startDate, endDate, "etf", "getExchangeAssetDaily");
        }
        if ("stock".equals(type)) {
            return getStockDaily(tsCode, startDate, endDate, null);
        }
        if ("index".equals(type)) {
            return getIndexDaily(tsCode, startDate, endDate, null);
        }
        if (usStock || fxOrCrypto) {
            int maxItems = resolveMaxParallelDailyQueries();
            List<String> tsCodes = parseBatchValues(tsCode);
            String limitError = batchLimitFailureIfExceeded("getExchangeAssetDaily", "tsCode", tsCodes, maxItems);
            if (limitError != null) {
                return limitError;
            }
            if (tsCodes.size() > 1) {
                return batchGetCoreAssetDaily(type, tsCodes, startDate, endDate, priceModeValue);
            }
            String singleTsCode = tsCodes.isEmpty() ? tsCode : tsCodes.get(0);
            return fetchCoreAssetDailySingle(singleTsCode, type, startDate, endDate, priceModeValue);
        }
        return fail("getExchangeAssetDaily", "INVALID_ARGUMENT", "Unsupported assetType: " + type,
                Map.of("assetType", type));
    }

    /**
     * getExchangeAssetDaily 的 advanced 模式：根据指数成分或申万行业成分批量拉取股票日线。
     *
     * <p>输入参数 {@code advancedPayload} 为 JSON 对象/字符串，结构示例：
     * <pre>
     * {
     *   "asset_type": "stock",
     *   "conditions": [
     *     {"type": "index_component", "index_code": "000300.SH", "start_date": "20240101", "end_date": "20241231"}
     *   ]
     * }
     * </pre>
     * 支持的条件类型：{@code index_component}、{@code sw_industry_l2_component}、{@code sw_industry_l3_component}。
     * 日期范围 {@code startDate}/{@code endDate} 用于日线拉取；conditions 中的日期用于确定成分股快照区间。</p>
     */
    public String getExchangeAssetDailyAdvanced(Map<String, Object> advancedPayload,
                                                 String assetType,
                                                 String startDate,
                                                 String endDate,
                                                 String priceMode) {
        String mode = nvl(priceMode).trim().toLowerCase();
        if (!mode.isBlank() && !"raw_ohlc".equals(mode)) {
            return fail("getExchangeAssetDaily", "INVALID_ARGUMENT", "Only priceMode=raw_ohlc is supported in v1",
                    Map.of("priceMode", nvl(priceMode)));
        }
        try {
            AdvancedSearchRequest request = AdvancedSearchRequest.from("getExchangeAssetDaily", advancedPayload, objectMapper);
            if (!"stock".equals(request.getAssetType())) {
                throw new AdvancedSearchException("INVALID_ARGUMENT",
                        "getExchangeAssetDaily advanced only supports asset_type=stock.");
            }
            if (request.getConditions().isEmpty()) {
                throw new AdvancedSearchException("INVALID_ARGUMENT",
                        "getExchangeAssetDaily advanced requires at least one condition.");
            }
            for (AdvancedSearchCondition condition : request.getConditions()) {
                if (!Set.of("index_component", "sw_industry_l2_component", "sw_industry_l3_component")
                        .contains(condition.getType())) {
                    throw new AdvancedSearchException("INVALID_ARGUMENT",
                            "Unsupported daily-fetch condition type: " + condition.getType());
                }
                if ("index_component".equals(condition.getType()) && domesticIndexService == null) {
                    return serviceUnavailable("getExchangeAssetDaily", "Index weight service is not available");
                }
                if (!"index_component".equals(condition.getType()) && indexCalendarService == null) {
                    return serviceUnavailable("getExchangeAssetDaily", "OnExchangeIndexCalendarService is not available");
                }
            }

            AdvancedSearchEngine engine = new AdvancedSearchEngine(
                    domesticIndexService, domesticListedAssetService, indexCalendarService);
            int maxCodes = resolveMaxParallelQueriesInAdvancedMode();
            List<String> stockCodes = engine.resolveStockCodes(request, maxCodes);
            List<String> upstreamErrors = engine.getUpstreamErrors();
            if (!upstreamErrors.isEmpty()) {
                return fail("getExchangeAssetDaily", "UPSTREAM_ERROR", String.join("; ", upstreamErrors), Map.of());
            }
            if (stockCodes.isEmpty()) {
                return fail("getExchangeAssetDaily", "NO_DATA", "No constituent stocks matched the advanced conditions",
                        Map.of("conditions", request.getCanonicalQuery().get("conditions")));
            }
            int maxConstituents = resolveMaxAdvancedDailyConstituentStocks();
            if (stockCodes.size() > maxConstituents) {
                return fail("getExchangeAssetDaily", "BATCH_LIMIT_EXCEEDED",
                        "Matched constituent stock count exceeds advanced daily limit: " + maxConstituents,
                        Map.of("matched_stock_count", stockCodes.size(), "limit", maxConstituents));
            }

            String normalizedStart = compactDate(startDate);
            String normalizedEnd = compactDate(endDate);
            if (convertToMsTimestamp(normalizedStart) <= 0 || convertToMsTimestamp(normalizedEnd) <= 0) {
                return fail("getExchangeAssetDaily", "INVALID_ARGUMENT",
                        policy("marketAdvancedDateFormatAdvice"),
                        Map.of("start_date", normalizedStart, "end_date", normalizedEnd));
            }

            List<String> headers = new ArrayList<>(DAILY_DATASET_HEADERS);
            String stableTsCode = buildAdvancedStableIdentity(request.getCanonicalQuery(), stockCodes);
            if (datasetWriter.isEnabled() && datasetRegistry.isEnabled()) {
                Optional<DatasetRegistry.DatasetMeta> reused = datasetRegistry.findReusable(
                        "stock_daily_advanced", stableTsCode, normalizedStart, normalizedEnd, headers);
                if (reused.isPresent()) {
                    return ok("getExchangeAssetDaily", advancedDailyResponse(
                            datasetDataFromMeta(stableTsCode, normalizedStart, normalizedEnd, headers, reused.get()),
                            stockCodes,
                            request,
                            reused.get().getRowCount()));
                }
            }

            AdvancedDailyFetchResult fetchResult = fetchStockDailyForCodes(
                    stockCodes, normalizedStart, normalizedEnd);
            if (!fetchResult.errors().isEmpty()) {
                return fail("getExchangeAssetDaily", "UPSTREAM_ERROR",
                        String.join("; ", fetchResult.errors()), Map.of("matched_stocks", stockCodes));
            }
            if (fetchResult.items().isEmpty()) {
                return fail("getExchangeAssetDaily", "NO_DATA",
                        "No daily data returned for matched constituent stocks",
                        Map.of("matched_stocks", stockCodes));
            }

            String datasetId = writeAdvancedDailyDataset(
                    "stock_daily_advanced", request.getCanonicalQuery(), stockCodes, normalizedStart, normalizedEnd, headers, fetchResult.items());
            List<Map<String, Object>> previewRows = selectDailyResultRows(
                    stockDailyPreviewRows(fetchResult.items(), List.of()));
            Map<String, Object> data = datasetData(
                    stableTsCode,
                    normalizedStart,
                    normalizedEnd,
                    headers,
                    datasetId,
                    fetchResult.items().size(),
                    datasetWriter.isEnabled() ? "created" : "inline",
                    false,
                    previewRows);
            return ok("getExchangeAssetDaily", advancedDailyResponse(
                    data, stockCodes, request, fetchResult.items().size()));
        } catch (AdvancedSearchException e) {
            return fail("getExchangeAssetDaily", e.getCode(), e.getMessage(), Map.of());
        } catch (ModelSendBlockedException blocked) {
            // try 内会读取市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail("getExchangeAssetDaily", "TOOL_ERROR", "Error executing advanced daily fetch",
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    @Tool
    public String getOffExchangeAssetDaily(String tsCode, String startDate, String endDate, String includeDataset) {
        return new MarketDataFundEtfTools(domesticFundService, domesticListedAssetService, datasetWriter, datasetRegistry, this,
                offExchangeAssetService)
                .getOffExchangeAssetDaily(tsCode, startDate, endDate, includeDataset);
    }

    /**
     * A 股资产特色数据查询（可转债日线 / AH 比价）。
     *
     * <p>指标库扩充新增的小众资产数据入口：转债与 AH 不属于四大资产类别，
     * 单独用这一个特色工具承载（仅此一个工具收这两类资产）。
     * 整段序列走 dataset 机制，方法计算转债收益/溢价、AH 溢价时复用。</p>
     */
    @Tool
    public String getSpecialAssetDaily(String tsCode, String assetType, String startDate, String endDate) {
        return new MarketDataSpecialAssetTools(domesticStockService, datasetWriter, datasetRegistry, this)
                .getSpecialAssetDaily(tsCode, assetType, startDate, endDate);
    }

    @Tool
    public String getEtfAdj(String tsCode, String startDate, String endDate) {
        return new MarketDataFundEtfTools(domesticFundService, domesticListedAssetService, datasetWriter, datasetRegistry, this,
                offExchangeAssetService)
                .getEtfAdj(tsCode, startDate, endDate);
    }

    @Tool
    public String getListedAssetShareSize(String tsCode, String startDate, String endDate, String exchange) {
        return new MarketDataFundEtfTools(domesticFundService, domesticListedAssetService, datasetWriter, datasetRegistry, this,
                offExchangeAssetService)
                .getListedAssetShareSize(tsCode, startDate, endDate, exchange);
    }

    /**
     * 查询指定区间内的交易日概览。
     *
     * <p>返回交易日总数、首个/最后交易日，所有日期均来自 alphafrog_trade_calendar。
     * exchange 支持 SSE/SZSE/BSE 与 NYSE/NASDAQ；NYSE/NASDAQ 的 yyyyMMdd 按 America/New_York 零点转毫秒。
     * first_trading_date/last_trading_date 是毫秒时间戳（与行情数据集里的 trade_date 一致）；
     * 当区间无交易日时为 0，便于调用方明确区分「无交易日」和「异常未返回」。</p>
     */
    @Tool
    public String getTradingDaysSummary(String startDate, String endDate, String exchange) {
        return new MarketDataCalendarTools(domesticIndexService, this)
                .getTradingDaysSummary(startDate, endDate, exchange);
    }

    /**
     * 判断单个或多个日期是否为交易日。
     *
     * <p>支持单日期、{@code |} 分隔或 JSON 数组批量查询；批量时按 calendar.maxItems 拆批并发执行。
     * exchange 支持 SSE/SZSE/BSE 与 NYSE/NASDAQ。
     * 返回字段 {@code calendar_record_found} 用于区分「该日期在日历表中无记录」和「有记录但休市」，
     * 防止 LLM 把数据缺口误判为节假日。</p>
     */
    @Tool
    public String isTradingDay(String date, String exchange) {
        return new MarketDataCalendarTools(domesticIndexService, this).isTradingDay(date, exchange);
    }

    /**
     * 通过 domesticListedAssetService 搜索 ETF。
     *
     * <p>被 {@link #searchAssetInfoSingle} 在 assetTypes 包含 etf 时调用，
     * 与 searchStock / searchIndex 等单条搜索方法保持相同返回结构。</p>
     */
    private String searchListedAssetEtfSingle(String query) {
        try {
            ListedAssetSearchRequest request = ListedAssetSearchRequest.newBuilder()
                    .setQuery(nvl(query))
                    .addAssetTypes("etf")
                    .setMarketScope("domestic")
                    .setLimit(20)
                    .build();
            ListedAssetSearchResponse response = domesticListedAssetService.searchListedAssets(request);
            if (response.getItemsCount() <= 0) {
                return fail("searchAssetInfo", "NO_DATA", "No ETF found for keyword", Map.of("keyword", nvl(query)));
            }
            List<Map<String, Object>> items = new ArrayList<>();
            response.getItemsList().stream().limit(20).forEach(item -> items.add(listedAssetInfoToRow(item)));
            return ok("searchAssetInfo", Map.of(
                    "query", nvl(query),
                    "count", response.getItemsCount(),
                    "returned", items.size(),
                    "items", items
            ));
        } catch (Exception e) {
            return fail("searchAssetInfo", "TOOL_ERROR", "Error searching ETF via DomesticListedAssetService",
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private String searchUsStockSingle(String query) {
        if (onExchangeAssetCoreService == null) {
            return serviceUnavailable("searchAssetInfo", "OnExchangeAssetCoreService is not available yet");
        }
        try {
            SearchAssetsResponse response = onExchangeAssetCoreService.searchAssets(
                    SearchAssetsRequest.newBuilder()
                            .setQuery(normalizeUsSearchQuery(query))
                            .setMarketScope("us")
                            .addAssetTypes("stock")
                            .setLimit(20)
                            .build());
            if (response.getItemsCount() <= 0) {
                return fail("searchAssetInfo", "NO_DATA", "No US stocks found for keyword",
                        Map.of("keyword", nvl(query)));
            }
            List<Map<String, Object>> items = new ArrayList<>();
            response.getItemsList().stream().limit(20).forEach(item -> items.add(assetInfoToSearchRow(item)));
            return ok("searchAssetInfo", Map.of(
                    "query", nvl(query),
                    "count", response.getItemsCount(),
                    "returned", items.size(),
                    "items", items
            ));
        } catch (Exception e) {
            return fail("searchAssetInfo", "TOOL_ERROR", "Error searching US stock",
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private String searchUsFundSingle(String query) {
        if (offExchangeAssetService == null) {
            return serviceUnavailable("searchAssetInfo", "OffExchangeAssetService is not available yet");
        }
        try {
            FundSearchResponse response = offExchangeAssetService.searchFunds(
                    FundSearchRequest.newBuilder()
                            .setQuery(normalizeUsSearchQuery(query))
                            .setMarketScope("us")
                            .build());
            if (response.getItemsCount() <= 0) {
                return fail("searchAssetInfo", "NO_DATA", "No US funds found for keyword",
                        Map.of("keyword", nvl(query)));
            }
            List<Map<String, Object>> items = new ArrayList<>();
            response.getItemsList().stream().limit(20).forEach(item -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ts_code", item.getTsCode());
                row.put("name", item.getName());
                items.add(row);
            });
            return ok("searchAssetInfo", Map.of(
                    "query", nvl(query),
                    "count", response.getItemsCount(),
                    "returned", items.size(),
                    "items", items
            ));
        } catch (Exception e) {
            return fail("searchAssetInfo", "TOOL_ERROR", "Error searching US fund",
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private Map<String, Object> assetInfoToSearchRow(AssetInfoItem item) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ts_code", item.getTsCode());
        row.put("name", item.getName());
        if (!item.getSymbol().isBlank()) {
            row.put("symbol", item.getSymbol());
        }
        if (!item.getExchange().isBlank()) {
            row.put("exchange", item.getExchange());
        }
        return row;
    }

    private String batchGetCoreAssetDaily(String assetType,
                                         List<String> tsCodes,
                                         String startDateStr,
                                         String endDateStr,
                                         String priceMode) {
        List<CompletableFuture<ResultRow>> futures = tsCodes.stream()
                .map(code -> supplyAsyncWithAgentContext(() -> {
                    String response = fetchCoreAssetDailySingle(code, assetType, startDateStr, endDateStr, priceMode);
                    Map<String, Object> payload = readJsonMap(response);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ts_code", code);
                    row.put("ok", Boolean.TRUE.equals(payload.get("ok")));
                    row.put("data", readNestedMap(payload.get("data")));
                    row.put("error", readNestedMap(payload.get("error")));
                    return new ResultRow(row);
                }))
                .toList();
        List<ResultRow> completed = futures.stream().map(CompletableFuture::join).toList();
        List<Map<String, Object>> results = completed.stream().map(ResultRow::row).toList();
        long successCount = results.stream().filter(it -> Boolean.TRUE.equals(it.get("ok"))).count();
        String normalizedStart = compactDate(startDateStr);
        String normalizedEnd = compactDate(endDateStr);
        String datasetKind = coreDailyDatasetKind(assetType, priceMode);
        List<String> headers = coreDailyHeaders(assetType);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("mode", "batch");
        data.put("ts_codes", tsCodes);
        data.put("asset_type", assetType);
        putUsPriceMode(data, assetType, priceMode);
        data.put("start_date", normalizedStart);
        data.put("end_date", normalizedEnd);
        data.put("results", results);
        data.put("success_count", successCount);
        data.put("failure_count", Math.max(0, results.size() - successCount));
        attachManifestIfEnabled(datasetKind, normalizedStart, normalizedEnd, tsCodes, headers, results, data);
        return ok("getExchangeAssetDaily", data);
    }

    private String fetchCoreAssetDailySingle(String tsCode,
                                            String assetType,
                                            String startDateStr,
                                            String endDateStr,
                                            String priceMode) {
        if (onExchangeAssetCoreService == null) {
            return serviceUnavailable("getExchangeAssetDaily", "OnExchangeAssetCoreService is not available yet");
        }
        String normalizedTsCode = normalizeTsCodeForType(nvl(tsCode).trim(), assetType);
        String normalizedStart = compactDate(startDateStr);
        String normalizedEnd = compactDate(endDateStr);
        ZoneId zone = coreDailyZone(assetType);
        long startDate = convertToMsTimestamp(normalizedStart, zone);
        long endDate = convertToMsTimestamp(normalizedEnd, zone);
        if (normalizedTsCode.isBlank() || startDate <= 0 || endDate <= 0) {
            return fail("getExchangeAssetDaily", "INVALID_ARGUMENT", policy("marketDateFormatAdvice"), Map.of(
                    "ts_code", normalizedTsCode,
                    "asset_type", assetType,
                    "start_date", normalizedStart,
                    "end_date", normalizedEnd
            ));
        }
        List<String> headers = coreDailyHeaders(assetType);
        String datasetKind = coreDailyDatasetKind(assetType, priceMode);
        try {
            if (datasetWriter.isEnabled() && datasetRegistry.isEnabled()) {
                return datasetRegistry.findReusable(datasetKind, normalizedTsCode, normalizedStart, normalizedEnd, headers)
                        .map(meta -> ok("getExchangeAssetDaily", withUsPriceMode(
                                datasetDataFromMeta(normalizedTsCode, normalizedStart, normalizedEnd, headers, meta),
                                assetType, priceMode)))
                        .orElseGet(() -> fetchCoreAssetDailyFromService(
                                normalizedTsCode, assetType, normalizedStart, normalizedEnd,
                                startDate, endDate, priceMode, headers, datasetKind));
            }
            return fetchCoreAssetDailyFromService(
                    normalizedTsCode, assetType, normalizedStart, normalizedEnd,
                    startDate, endDate, priceMode, headers, datasetKind);
        } catch (ModelSendBlockedException blocked) {
            throw blocked;
        } catch (Exception e) {
            return fail("getExchangeAssetDaily", "TOOL_ERROR", "Error fetching core asset daily data",
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private String fetchCoreAssetDailyFromService(String tsCode,
                                                 String assetType,
                                                 String startDateStr,
                                                 String endDateStr,
                                                 long startDate,
                                                 long endDate,
                                                 String priceMode,
                                                 List<String> headers,
                                                 String datasetKind) {
        try {
            List<Map<String, Object>> previewRows;
            int rowCount;
            String datasetId = "";
            if ("us_stock".equals(assetType)) {
                String effectivePriceMode = priceMode.isBlank() ? "raw_ohlc" : priceMode;
                GetAssetDailyResponse response = onExchangeAssetCoreService.getAssetDaily(
                        GetAssetDailyRequest.newBuilder()
                                .setTsCode(tsCode)
                                .setAssetType("us_stock")
                                .setStartDate(startDate)
                                .setEndDate(endDate)
                                .addAllIncludeColumns(US_STOCK_INCLUDE_COLUMNS)
                                .setPriceMode(effectivePriceMode)
                                .build());
                if (response.getItemsCount() <= 0) {
                    return fail("getExchangeAssetDaily", "NO_DATA", "No daily US stock data found", Map.of(
                            "ts_code", tsCode, "asset_type", assetType,
                            "start_date", startDateStr, "end_date", endDateStr));
                }
                rowCount = response.getItemsCount();
                if (datasetWriter.isEnabled()) {
                    datasetId = writeCoreDailyDataset(datasetKind, assetType, tsCode, startDateStr, endDateStr, headers,
                            response.getItemsList(), this::usStockDailyDatasetRow);
                }
                previewRows = selectDailyResultRows(usStockDailyPreviewRows(response.getItemsList()));
            } else if ("fx".equals(assetType)) {
                GetFxDailyResponse response = onExchangeAssetCoreService.getFxDaily(
                        GetFxDailyRequest.newBuilder()
                                .setTsCode(tsCode)
                                .setStartDate(startDate)
                                .setEndDate(endDate)
                                .build());
                if (response.getItemsCount() <= 0) {
                    return fail("getExchangeAssetDaily", "NO_DATA", "No daily FX data found", Map.of(
                            "ts_code", tsCode, "asset_type", assetType,
                            "start_date", startDateStr, "end_date", endDateStr));
                }
                rowCount = response.getItemsCount();
                if (datasetWriter.isEnabled()) {
                    datasetId = writeCoreDailyDataset(datasetKind, assetType, tsCode, startDateStr, endDateStr, headers,
                            response.getItemsList(), this::fxDailyDatasetRow);
                }
                previewRows = selectDailyResultRows(fxDailyPreviewRows(response.getItemsList()));
            } else if ("crypto".equals(assetType)) {
                GetCryptoDailyResponse response = onExchangeAssetCoreService.getCryptoDaily(
                        GetCryptoDailyRequest.newBuilder()
                                .setTsCode(tsCode)
                                .setStartDate(startDate)
                                .setEndDate(endDate)
                                .build());
                if (response.getItemsCount() <= 0) {
                    return fail("getExchangeAssetDaily", "NO_DATA", "No daily crypto data found", Map.of(
                            "ts_code", tsCode, "asset_type", assetType,
                            "start_date", startDateStr, "end_date", endDateStr));
                }
                rowCount = response.getItemsCount();
                if (datasetWriter.isEnabled()) {
                    datasetId = writeCoreDailyDataset(datasetKind, assetType, tsCode, startDateStr, endDateStr, headers,
                            response.getItemsList(), this::cryptoDailyDatasetRow);
                }
                previewRows = selectDailyResultRows(cryptoDailyPreviewRows(response.getItemsList()));
            } else {
                return fail("getExchangeAssetDaily", "INVALID_ARGUMENT", "Unsupported assetType: " + assetType,
                        Map.of("assetType", assetType));
            }
            String source = datasetId == null || datasetId.isBlank() ? "inline" : "created";
            Map<String, Object> data = datasetData(
                    tsCode, startDateStr, endDateStr, headers, nvl(datasetId), rowCount, source, false, previewRows);
            return ok("getExchangeAssetDaily", withUsPriceMode(data, assetType, priceMode));
        } catch (ModelSendBlockedException blocked) {
            throw blocked;
        } catch (Exception e) {
            return fail("getExchangeAssetDaily", "TOOL_ERROR", "Error fetching core asset daily data",
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private <T> String writeCoreDailyDataset(String datasetKind,
                                            String assetType,
                                            String tsCode,
                                            String startDateStr,
                                            String endDateStr,
                                            List<String> headers,
                                            List<T> items,
                                            Function<T, List<Object>> rowMapper) {
        String runId = AgentContext.getRunId();
        String prefix = (runId != null ? runId : "shared") + "-" + assetType;
        String datasetId = datasetWriter.writeDataset(
                datasetKind, prefix, tsCode, startDateStr, endDateStr, items, headers, rowMapper);
        if (datasetRegistry.isEnabled() && datasetId != null && !datasetId.isBlank()) {
            datasetRegistry.registerDataset(datasetKind, tsCode, startDateStr, endDateStr, headers, datasetId, items.size());
        }
        return nvl(datasetId);
    }

    private List<Object> usStockDailyDatasetRow(AssetDailyItem item) {
        return Arrays.asList(
                item.getTsCode(),
                item.getTradeDate(),
                item.hasOpen() ? item.getOpen() : null,
                item.hasHigh() ? item.getHigh() : null,
                item.hasLow() ? item.getLow() : null,
                item.hasClose() ? item.getClose() : null,
                item.hasVol() ? item.getVol() : null,
                item.hasAdjClose() ? item.getAdjClose() : null,
                item.hasDivCash() ? item.getDivCash() : null,
                item.hasSplitFactor() ? item.getSplitFactor() : null
        );
    }

    private List<Map<String, Object>> usStockDailyPreviewRows(List<AssetDailyItem> items) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AssetDailyItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_code", item.getTsCode());
            row.put("trade_date", item.getTradeDate());
            row.put("open", item.hasOpen() ? item.getOpen() : null);
            row.put("high", item.hasHigh() ? item.getHigh() : null);
            row.put("low", item.hasLow() ? item.getLow() : null);
            row.put("close", item.hasClose() ? item.getClose() : null);
            row.put("vol", item.hasVol() ? item.getVol() : null);
            row.put("adj_close", item.hasAdjClose() ? item.getAdjClose() : null);
            row.put("div_cash", item.hasDivCash() ? item.getDivCash() : null);
            row.put("split_factor", item.hasSplitFactor() ? item.getSplitFactor() : null);
            rows.add(row);
        }
        return rows;
    }

    private List<Object> fxDailyDatasetRow(FxDailyItem item) {
        return Arrays.asList(
                item.getTsCode(),
                item.getTradeDate(),
                item.hasOpen() ? item.getOpen() : null,
                item.hasHigh() ? item.getHigh() : null,
                item.hasLow() ? item.getLow() : null,
                item.hasClose() ? item.getClose() : null
        );
    }

    private List<Map<String, Object>> fxDailyPreviewRows(List<FxDailyItem> items) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (FxDailyItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_code", item.getTsCode());
            row.put("trade_date", item.getTradeDate());
            row.put("open", item.hasOpen() ? item.getOpen() : null);
            row.put("high", item.hasHigh() ? item.getHigh() : null);
            row.put("low", item.hasLow() ? item.getLow() : null);
            row.put("close", item.hasClose() ? item.getClose() : null);
            rows.add(row);
        }
        return rows;
    }

    private List<Object> cryptoDailyDatasetRow(CryptoDailyItem item) {
        return Arrays.asList(
                item.getTsCode(),
                item.getTradeDate(),
                item.hasOpen() ? item.getOpen() : null,
                item.hasHigh() ? item.getHigh() : null,
                item.hasLow() ? item.getLow() : null,
                item.hasClose() ? item.getClose() : null,
                item.hasVolume() ? item.getVolume() : null
        );
    }

    private List<Map<String, Object>> cryptoDailyPreviewRows(List<CryptoDailyItem> items) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (CryptoDailyItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_code", item.getTsCode());
            row.put("trade_date", item.getTradeDate());
            row.put("open", item.hasOpen() ? item.getOpen() : null);
            row.put("high", item.hasHigh() ? item.getHigh() : null);
            row.put("low", item.hasLow() ? item.getLow() : null);
            row.put("close", item.hasClose() ? item.getClose() : null);
            row.put("volume", item.hasVolume() ? item.getVolume() : null);
            rows.add(row);
        }
        return rows;
    }

    private static String coreDailyDatasetKind(String assetType) {
        return coreDailyDatasetKind(assetType, null);
    }

    private static String coreDailyDatasetKind(String assetType, String priceMode) {
        if ("us_stock".equals(assetType)) {
            return "us_stock_daily_" + effectiveUsPriceMode(priceMode);
        }
        return switch (assetType) {
            case "fx" -> "fx_daily";
            case "crypto" -> "crypto_daily";
            default -> assetType + "_daily";
        };
    }

    private static String effectiveUsPriceMode(String priceMode) {
        return priceMode == null || priceMode.isBlank() ? "raw_ohlc" : priceMode;
    }

    private static String usPriceModeLabel(String priceMode) {
        return "adjusted".equals(priceMode) ? "CRSP 复权开高低收" : "未复权开高低收";
    }

    private static Map<String, Object> withUsPriceMode(Map<String, Object> data, String assetType, String priceMode) {
        data.put("asset_type", assetType);
        putUsPriceMode(data, assetType, priceMode);
        return data;
    }

    private static void putUsPriceMode(Map<String, Object> data, String assetType, String priceMode) {
        if (!"us_stock".equals(assetType) || data == null) {
            return;
        }
        String mode = effectiveUsPriceMode(priceMode);
        data.put("price_mode", mode);
        data.put("price_mode_label", usPriceModeLabel(mode));
    }

    private String normalizeTsCodeForType(String raw, String assetType) {
        if (raw == null || raw.isBlank()) {
            return raw == null ? "" : raw;
        }
        return switch (nvl(assetType)) {
            case "fx" -> TiingoTsCodeNormalizer.normalizeFx(raw);
            case "crypto" -> TiingoTsCodeNormalizer.normalizeCrypto(raw);
            case "us_stock", "us_fund" -> TiingoTsCodeNormalizer.normalizeUsEquity(raw);
            default -> raw;
        };
    }

    private String normalizeUsSearchQuery(String query) {
        String trimmed = nvl(query).trim();
        if (trimmed.isEmpty() || trimmed.contains(" ")) {
            return trimmed;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.endsWith(".FX")) {
            return TiingoTsCodeNormalizer.normalizeFx(trimmed);
        }
        if (upper.endsWith(".CRYPTO")) {
            return TiingoTsCodeNormalizer.normalizeCrypto(trimmed);
        }
        if (upper.endsWith(".US") || upper.contains(".") || upper.contains("-")) {
            return TiingoTsCodeNormalizer.normalizeUsEquity(trimmed);
        }
        return trimmed;
    }

    private static List<String> coreDailyHeaders(String assetType) {
        return switch (assetType) {
            case "us_stock" -> US_STOCK_DAILY_HEADERS;
            case "fx" -> FX_DAILY_HEADERS;
            case "crypto" -> CRYPTO_DAILY_HEADERS;
            default -> DAILY_DATASET_HEADERS;
        };
    }

    private static ZoneId coreDailyZone(String assetType) {
        return "us_stock".equals(assetType) ? ZONE_NEW_YORK : ZONE_UTC;
    }

    /**
     * ETF 批量日线查询：通过 domesticListedAssetService 并发获取多只 ETF 的日线数据。
     *
     * <p>Phase 1 manifest 仅由 {@link #getExchangeAssetDaily} 的 ETF 批量路径调用；
     * {@link #getOffExchangeAssetDaily} 不走本方法，也不 emit manifest。</p>
     *
     * <p>与 {@link #batchGetDaily} 的区别：
     * batchGetDaily 针对股票/指数，走 domesticStockService / domesticIndexService；
     * 而 ETF 属于「场内资产」，走 domesticListedAssetService，统一入口为 {@link #fetchListedAssetDailySingle}。</p>
     */
    private String batchGetListedAssetDaily(String toolName,
                                            List<String> tsCodes,
                                            String startDateStr,
                                            String endDateStr) {
        List<CompletableFuture<ResultRow>> futures = tsCodes.stream()
                .map(code -> supplyAsyncWithAgentContext(() -> {
                    String response = fetchListedAssetDailySingle(code, startDateStr, endDateStr, "etf", toolName);
                    Map<String, Object> payload = readJsonMap(response);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ts_code", code);
                    row.put("ok", Boolean.TRUE.equals(payload.get("ok")));
                    row.put("data", readNestedMap(payload.get("data")));
                    row.put("error", readNestedMap(payload.get("error")));
                    return new ResultRow(row);
                }))
                .toList();

        List<ResultRow> completed = futures.stream().map(CompletableFuture::join).toList();
        List<Map<String, Object>> results = completed.stream().map(ResultRow::row).toList();
        long successCount = results.stream().filter(it -> Boolean.TRUE.equals(it.get("ok"))).count();
        String normalizedStart = compactDate(startDateStr);
        String normalizedEnd = compactDate(endDateStr);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("mode", "batch");
        data.put("ts_codes", tsCodes);
        data.put("asset_type", "etf");
        data.put("start_date", normalizedStart);
        data.put("end_date", normalizedEnd);
        data.put("results", results);
        data.put("success_count", successCount);
        data.put("failure_count", Math.max(0, results.size() - successCount));
        attachManifestIfEnabled("etf_daily", normalizedStart, normalizedEnd, tsCodes, DAILY_DATASET_HEADERS, results, data);
        return ok(toolName, data);
    }

    private String fetchListedAssetDailySingle(String tsCode,
                                               String startDateStr,
                                               String endDateStr,
                                               String assetType,
                                               String toolName) {
        String normalizedTsCode = nvl(tsCode).trim();
        String normalizedStart = compactDate(startDateStr);
        String normalizedEnd = compactDate(endDateStr);
        long startDate = convertToMsTimestamp(normalizedStart);
        long endDate = convertToMsTimestamp(normalizedEnd);
        if (startDate <= 0 || endDate <= 0) {
            return fail(toolName, "INVALID_ARGUMENT", policy("marketDateFormatAdvice"), Map.of(
                    "ts_code", normalizedTsCode,
                    "start_date", normalizedStart,
                    "end_date", normalizedEnd
            ));
        }

        List<String> headers = Arrays.asList("ts_code", "trade_date", "open", "high", "low", "close", "pre_close", "change", "pct_chg", "vol", "amount");
        String datasetKind = "etf".equals(assetType) ? "etf_daily" : "listed_asset_daily";
        try {
            if (datasetWriter.isEnabled() && datasetRegistry.isEnabled()) {
                return datasetRegistry.findReusable(datasetKind, normalizedTsCode, normalizedStart, normalizedEnd, headers)
                        .map(meta -> ok(toolName, datasetDataFromMeta(
                                normalizedTsCode, normalizedStart, normalizedEnd, headers, meta)))
                        .orElseGet(() -> fetchListedAssetDailyFromService(
                                normalizedTsCode, normalizedStart, normalizedEnd, assetType, toolName, headers, datasetKind));
            }
            return fetchListedAssetDailyFromService(
                    normalizedTsCode, normalizedStart, normalizedEnd, assetType, toolName, headers, datasetKind);
        } catch (ModelSendBlockedException blocked) {
            // 内层日线读取可能读到市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail(toolName, "TOOL_ERROR", "Error fetching listed asset daily data", Map.of("message", nvl(e.getMessage())));
        }
    }

    private String fetchListedAssetDailyFromService(String tsCode,
                                                    String startDateStr,
                                                    String endDateStr,
                                                    String assetType,
                                                    String toolName,
                                                    List<String> headers,
                                                    String datasetKind) {
        try {
            ListedAssetDailyRequest request = ListedAssetDailyRequest.newBuilder()
                    .setTsCode(tsCode)
                    .setAssetType(assetType)
                    .setStartDate(convertToMsTimestamp(startDateStr))
                    .setEndDate(convertToMsTimestamp(endDateStr))
                    .setPriceMode("raw_ohlc")
                    .build();
            ListedAssetDailyResponse response = domesticListedAssetService.getListedAssetDaily(request);
            if (response.getItemsCount() <= 0) {
                return fail(toolName, "NO_DATA", "No daily listed asset data found", Map.of(
                        "ts_code", tsCode,
                        "asset_type", assetType,
                        "start_date", startDateStr,
                        "end_date", endDateStr
                ));
            }

            // ── 复权因子：ETF 尝试补充 adj_factor 列 ──
            Map<Long, Double> adjFactorMap = new LinkedHashMap<>();
            if ("etf".equals(assetType)) {
                try {
                    ListedAssetAdjFactorRequest adjRequest = ListedAssetAdjFactorRequest.newBuilder()
                            .setTsCode(tsCode)
                            .setStartDate(convertToMsTimestamp(startDateStr))
                            .setEndDate(convertToMsTimestamp(endDateStr))
                            .build();
                    ListedAssetAdjFactorResponse adjResponse = domesticListedAssetService.getListedAssetAdjFactors(adjRequest);
                    adjResponse.getItemsList().forEach(item -> adjFactorMap.put(item.getTradeDate(), item.getAdjFactor()));
                } catch (Exception e) {
                    log.warn("Adj factor fetch failed for {}, continuing without: {}", tsCode, e.getMessage());
                }
            }

            List<String> effectiveHeaders = new ArrayList<>(headers);
            boolean hasAdjFactor = !adjFactorMap.isEmpty();
            if (hasAdjFactor) {
                effectiveHeaders.add("adj_factor");
            }

            if (datasetWriter.isEnabled()) {
                String runId = AgentContext.getRunId();
                String prefix = (runId != null ? runId : "shared") + "-" + assetType;
                String datasetId = datasetWriter.writeDataset(datasetKind, prefix, tsCode, startDateStr, endDateStr, response.getItemsList(), effectiveHeaders, item -> {
                    List<Object> row = new ArrayList<>(Arrays.asList(
                            item.getTsCode(), item.getTradeDate(), item.getOpen(), item.getHigh(), item.getLow(), item.getClose(),
                            item.hasPreClose() ? item.getPreClose() : null,
                            item.hasChange() ? item.getChange() : null,
                            item.hasPctChg() ? item.getPctChg() : null,
                            item.hasVol() ? item.getVol() : null,
                            item.hasAmount() ? item.getAmount() : null
                    ));
                    if (hasAdjFactor) {
                        row.add(adjFactorMap.get(item.getTradeDate()));
                    }
                    return row;
                });
                if (datasetRegistry.isEnabled()) {
                    datasetRegistry.registerDataset(datasetKind, tsCode, startDateStr, endDateStr, effectiveHeaders, datasetId, response.getItemsCount());
                }
                return ok(toolName, datasetData(
                        tsCode,
                        startDateStr,
                        endDateStr,
                        effectiveHeaders,
                        datasetId,
                        response.getItemsCount(),
                        "created",
                        false,
                        selectDailyResultRows(exchangeAssetDailyPreviewRows(
                                response.getItemsList(), hasAdjFactor, adjFactorMap))
                ));
            }

            List<Map<String, Object>> previewRows = selectDailyResultRows(
                    exchangeAssetDailyPreviewRows(response.getItemsList(), hasAdjFactor, adjFactorMap));
            Map<String, Object> data = datasetData(
                    tsCode,
                    startDateStr,
                    endDateStr,
                    effectiveHeaders,
                    "",
                    response.getItemsCount(),
                    "inline",
                    false,
                    previewRows
            );
            data.put("asset_type", assetType);
            return ok(toolName, data);
        } catch (ModelSendBlockedException blocked) {
            // 内层复权因子路径可能上抛发送阻止异常，这里必须原样转出，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail(toolName, "TOOL_ERROR", "Error fetching listed asset daily data", Map.of("message", nvl(e.getMessage())));
        }
    }

    private Map<String, Object> listedAssetInfoToRow(ListedAssetInfoItem item) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ts_code", item.getTsCode());
        row.put("name", item.getName());
        row.put("asset_type", item.getAssetType());
        if (item.hasExchange()) {
            row.put("exchange", item.getExchange());
        }
        if (item.hasIndexCode()) {
            row.put("index_code", item.getIndexCode());
        }
        if (item.hasIndexName()) {
            row.put("index_name", item.getIndexName());
        }
        if (item.hasEtfType()) {
            row.put("etf_type", item.getEtfType());
        }
        if (item.hasManagerName()) {
            row.put("manager_name", item.getManagerName());
        }
        return row;
    }

    /**
     * 通用批量搜索执行：为每个查询创建一个 {@link CompletableFuture} 并发执行，最后聚合结果。
     *
     * <p>结果格式：统一返回 {@code {mode:"batch", queries, results, success_count, failure_count}}，
     * 每个 result 包含 {@code {query, ok, data, error}}，便于 LLM 判断哪些查询成功、哪些失败。</p>
     *
     * @param toolName   当前工具名
     * @param queries    查询列表
     * @param singleCall 单条查询的函数引用（如 {@code this::searchStockSingle}）
     * @return 批量结果的 JSON 字符串
     */
    private String batchSearch(String toolName, List<String> queries, Function<String, String> singleCall) {
        List<CompletableFuture<ResultRow>> futures = queries.stream()
                .map(query -> supplyAsyncWithAgentContext(() -> {
                    String response = singleCall.apply(query);
                    Map<String, Object> payload = readJsonMap(response);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("query", query);
                    row.put("ok", Boolean.TRUE.equals(payload.get("ok")));
                    row.put("data", readNestedMap(payload.get("data")));
                    row.put("error", readNestedMap(payload.get("error")));
                    return new ResultRow(row);
                }))
                .toList();

        List<ResultRow> completed = futures.stream().map(CompletableFuture::join).toList();
        List<Map<String, Object>> results = completed.stream().map(ResultRow::row).toList();
        long successCount = results.stream().filter(it -> Boolean.TRUE.equals(it.get("ok"))).count();

        return ok(toolName, Map.of(
                "mode", "batch",
                "queries", queries,
                "results", results,
                "success_count", successCount,
                "failure_count", Math.max(0, results.size() - successCount)
        ));
    }

    /**
     * 批量日线数据查询：为每个 tsCode 并发执行单条日线查询（股票或指数），最后聚合结果。
     *
     * <p>与 {@link #batchSearch} 的区别：日报查询需要额外的日期范围参数，且按 ts_code 聚合而非 query。</p>
     */
    private String batchGetDaily(String toolName,
                                 List<String> tsCodes,
                                 String startDateStr,
                                 String endDateStr,
                                 boolean stock,
                                 List<String> optionalColumns) {
        List<CompletableFuture<ResultRow>> futures = tsCodes.stream()
                .map(code -> supplyAsyncWithAgentContext(() -> {
                    String response = stock
                            ? getStockDailySingle(code, startDateStr, endDateStr, optionalColumns)
                            : getIndexDailySingle(code, startDateStr, endDateStr, optionalColumns);
                    Map<String, Object> payload = readJsonMap(response);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ts_code", code);
                    row.put("ok", Boolean.TRUE.equals(payload.get("ok")));
                    row.put("data", readNestedMap(payload.get("data")));
                    row.put("error", readNestedMap(payload.get("error")));
                    return new ResultRow(row);
                }))
                .toList();

        List<ResultRow> completed = futures.stream().map(CompletableFuture::join).toList();
        List<Map<String, Object>> results = completed.stream().map(ResultRow::row).toList();
        long successCount = results.stream().filter(it -> Boolean.TRUE.equals(it.get("ok"))).count();
        String normalizedStart = compactDate(startDateStr);
        String normalizedEnd = compactDate(endDateStr);
        String dataType = stock ? "stock_daily" : "index_daily";

        List<String> columns = new ArrayList<>(DAILY_DATASET_HEADERS);
        columns.addAll(optionalColumns);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("mode", "batch");
        data.put("ts_codes", tsCodes);
        data.put("start_date", normalizedStart);
        data.put("end_date", normalizedEnd);
        data.put("results", results);
        data.put("success_count", successCount);
        data.put("failure_count", Math.max(0, results.size() - successCount));
        attachManifestIfEnabled(dataType, normalizedStart, normalizedEnd, tsCodes, columns, results, data);
        return ok(toolName, data);
    }

    /**
     * batch 日线结果上附加 manifest 顶层 dataset_id（Phase 1 B 块）。
     * flag off 或写失败时保留旧 batch 结构，仅补 atomic {@code dataset_ids}。
     */
    private void attachManifestIfEnabled(String dataType,
                                         String startDate,
                                         String endDate,
                                         List<String> tsCodes,
                                         List<String> columns,
                                         List<Map<String, Object>> results,
                                         Map<String, Object> data) {
        data.put("dataset_ids", collectAtomicDatasetIds(results));

        if (!resolveEmitManifest() || !manifestWriter.isEnabled() || !datasetRegistry.isEnabled()) {
            return;
        }

        List<DatasetManifest.ManifestMember> members = buildManifestMembers(results, startDate, endDate, columns);
        long readyCount = members.stream()
                .filter(member -> DatasetManifest.ManifestMember.STATUS_READY.equals(member.getStatus()))
                .count();
        if (readyCount <= 0) {
            return;
        }

        int failedCount = (int) members.stream()
                .filter(member -> DatasetManifest.ManifestMember.STATUS_FAILED.equals(member.getStatus()))
                .count();
        int totalRowCount = members.stream()
                .filter(member -> DatasetManifest.ManifestMember.STATUS_READY.equals(member.getStatus()))
                .mapToInt(DatasetManifest.ManifestMember::getRowCount)
                .sum();

        try {
            List<String> currentReadyDatasetIds = members.stream()
                    .filter(member -> DatasetManifest.ManifestMember.STATUS_READY.equals(member.getStatus()))
                    .map(DatasetManifest.ManifestMember::getDatasetId)
                    .filter(id -> id != null && !id.isBlank())
                    .toList();
            Optional<DatasetRegistry.ManifestMeta> existing = datasetRegistry.findReusableManifest(
                    dataType, startDate, endDate, tsCodes, columns, currentReadyDatasetIds);
            String manifestId = existing.map(DatasetRegistry.ManifestMeta::getManifestId).orElseGet(() -> {
                String id = manifestWriter.writeManifest(dataType, startDate, endDate, members, totalRowCount, columns);
                if (id != null) {
                    datasetRegistry.registerManifest(
                            dataType,
                            startDate,
                            endDate,
                            tsCodes,
                            columns,
                            id,
                            members.size(),
                            (int) readyCount,
                            failedCount,
                            totalRowCount);
                }
                return id;
            });

            if (manifestId != null && !manifestId.isBlank()) {
                data.put("dataset_id", manifestId);
                data.put("manifest_id", manifestId);
                data.put("manifest", Map.of(
                        "member_count", members.size(),
                        "ready_count", readyCount,
                        "failed_count", failedCount,
                        "total_row_count", totalRowCount
                ));
            }
        } catch (RuntimeException e) {
            log.warn("Manifest write failed for batch {} {}-{}: {}", dataType, startDate, endDate, e.getMessage());
        }
    }

    private List<String> collectAtomicDatasetIds(List<Map<String, Object>> results) {
        List<String> datasetIds = new ArrayList<>();
        for (Map<String, Object> row : results) {
            if (!Boolean.TRUE.equals(row.get("ok"))) {
                continue;
            }
            Map<String, Object> rowData = readNestedMap(row.get("data"));
            String datasetId = nvl((String) rowData.get("dataset_id"));
            if (!datasetId.isBlank()) {
                datasetIds.add(datasetId);
            }
        }
        return datasetIds;
    }

    private List<DatasetManifest.ManifestMember> buildManifestMembers(List<Map<String, Object>> results,
                                                                        String startDate,
                                                                        String endDate,
                                                                        List<String> columns) {
        List<DatasetManifest.ManifestMember> members = new ArrayList<>();
        for (Map<String, Object> row : results) {
            String tsCode = nvl((String) row.get("ts_code"));
            boolean ok = Boolean.TRUE.equals(row.get("ok"));
            Map<String, Object> rowData = readNestedMap(row.get("data"));
            Map<String, Object> rowError = readNestedMap(row.get("error"));

            if (ok) {
                String datasetId = nvl((String) rowData.get("dataset_id"));
                String memberStartDate = firstNonBlankString(rowData.get("start_date"), startDate);
                String memberEndDate = firstNonBlankString(rowData.get("end_date"), endDate);
                if (datasetId.isBlank()) {
                    members.add(DatasetManifest.ManifestMember.builder()
                            .tsCode(tsCode)
                            .status(DatasetManifest.ManifestMember.STATUS_FAILED)
                            .startDate(memberStartDate)
                            .endDate(memberEndDate)
                            .columns(columns)
                            .errorCode("MISSING_DATASET_ID")
                            .errorMessage("batch row ok but dataset_id missing")
                            .build());
                    continue;
                }
                int rowCount = 0;
                Object rows = rowData.get("rows");
                if (rows instanceof Number number) {
                    rowCount = number.intValue();
                }
                members.add(DatasetManifest.ManifestMember.builder()
                        .tsCode(tsCode)
                        .datasetId(datasetId)
                        .status(DatasetManifest.ManifestMember.STATUS_READY)
                        .rowCount(rowCount)
                        .startDate(memberStartDate)
                        .endDate(memberEndDate)
                        .columns(columns)
                        .build());
                continue;
            }

            String errorCode = nvl((String) rowError.get("code"));
            String errorMessage = nvl((String) rowError.get("message"));
            members.add(DatasetManifest.ManifestMember.builder()
                    .tsCode(tsCode)
                    .status(DatasetManifest.ManifestMember.STATUS_FAILED)
                    .startDate(startDate)
                    .endDate(endDate)
                    .columns(columns)
                    .errorCode(errorCode.isBlank() ? "BATCH_ITEM_FAILED" : errorCode)
                    .errorMessage(errorMessage)
                    .build());
        }
        return members;
    }

    /**
     * 解析批量参数值，支持两种格式：JSON 数组或 {@code |} 分隔符。
     *
     * <p>解析策略（按优先级）：</p>
     * <ol>
     *   <li>若参数以 {@code [} 开头且以 {@code ]} 结尾，尝试作为 JSON 数组解析；</li>
     *   <li>JSON 解析失败或不是数组格式，回退到 {@code |} 分隔符分割；</li>
     *   <li>若分割后仍为空且原始文本非空，将原始文本作为单个值返回。</li>
     * </ol>
     *
     * <p>使用 {@link LinkedHashSet} 去重同时保留顺序。</p>
     *
     * @param raw 原始参数值，如 "000001.SZ|600519.SH" 或 "["000001.SZ","600519.SH"]"
     * @return 解析后的非空值列表
     */
    List<String> parseBatchValues(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> values = new LinkedHashSet<>();
        String text = raw.trim();

        if (text.startsWith("[") && text.endsWith("]")) {
            try {
                List<?> arr = objectMapper.readValue(text, List.class);
                for (Object item : arr) {
                    String value = item == null ? "" : String.valueOf(item).trim();
                    if (!value.isBlank()) {
                        values.add(value);
                    }
                }
            } catch (Exception ignore) {
                // fallback to split mode
            }
        }

        if (values.isEmpty()) {
            String[] parts = text.split("\\|");
            for (String part : parts) {
                String value = part == null ? "" : part.trim();
                if (!value.isBlank()) {
                    values.add(value);
                }
            }
        }

        if (values.isEmpty() && !text.isBlank()) {
            values.add(text);
        }
        return new ArrayList<>(values);
    }

    /**
     * 检查批量参数是否超过当前并行限制，若超过则返回统一的 BATCH_LIMIT_EXCEEDED 错误响应。
     *
     * <p>这是防止 LLM 无节制批量查询的关键防线：
     * 所有支持批量的工具在调用前都会先调用此方法，若返回值非空则直接将该错误返回给 LLM，
     * 而不是继续执行可能耗尽资源的批量操作。</p>
     *
     * @param toolName     当前工具名，用于构造错误响应
     * @param argumentName 被检查的参数名，如 "tsCode" / "keyword"
     * @param values       解析后的批量值列表
     * @param maxItems     当前允许的并行查询上限（来自 {@link #resolveMaxParallelSearchQueries} 或 {@link #resolveMaxParallelDailyQueries}）
     * @return 若未超限返回 null；若超限返回 JSON 格式的错误响应字符串
     */
    String batchLimitFailureIfExceeded(String toolName, String argumentName, List<String> values, int maxItems) {
        if (values == null || values.size() <= Math.max(1, maxItems)) {
            return null;
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("argument", argumentName);
        details.put("actual_items", values.size());
        details.put("max_items", Math.max(1, maxItems));
        details.put("requested_values", values);
        details.put("hint", policy("marketBatchLimitAdvice"));
        return fail(toolName, "BATCH_LIMIT_EXCEEDED", "Batch size exceeds the current parallel limit.", details);
    }

    /**
     * 解析搜索类工具的当前最大并行查询数。
     *
     * <p>配置优先级：Nacos 热加载配置 > classpath 默认配置 > 硬编码默认值（3）。
     * 最终值被钳制在 [1, 20] 范围内，防止配置错误导致过大或过小的限制。</p>
     *
     * @return 当前搜索类工具允许的最大并行查询数
     */
    private int resolveMaxParallelSearchQueries() {
        int local = localConfigLoader == null ? 0 : localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelSearchQueries)
                .orElse(0);
        if (local > 0) {
            return clamp(local, 1, 20);
        }
        int base = Optional.ofNullable(llmProperties.getRuntime())
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelSearchQueries)
                .orElse(0);
        if (base > 0) {
            return clamp(base, 1, 20);
        }
        return 3;
    }

    /**
     * 解析 batch manifest 输出开关。
     *
     * <p>配置优先级：Nacos 热加载 {@code tools.marketData.batch.emitManifest}
     * ＞ Spring 启动配置 {@code agent.tools.market-data.batch.emit-manifest}
     * ＞ 默认 false。这样新功能开关可以通过 agent-llm.json 推送热生效。</p>
     */
    private boolean resolveEmitManifest() {
        if (localConfigLoader == null) {
            return emitManifest;
        }
        return localConfigLoader.current()
                .map(AgentLlmProperties::getTools)
                .map(AgentLlmProperties.Tools::getMarketData)
                .map(AgentLlmProperties.MarketData::getBatch)
                .map(AgentLlmProperties.MarketDataBatch::getEmitManifest)
                .orElse(emitManifest);
    }

    /**
     * 解析日线类工具的当前最大并行查询数。
     *
     * <p>配置优先级与搜索类相同，硬编码默认值为 2（日线查询通常比搜索更耗时，默认限制更严格）。
     * 最终值同样被钳制在 [1, 20] 范围内。</p>
     *
     * @return 当前日线类工具允许的最大并行查询数
     */
    private int resolveMaxParallelDailyQueries() {
        int local = localConfigLoader == null ? 0 : localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelDailyQueries)
                .orElse(0);
        if (local > 0) {
            return clamp(local, 1, 20);
        }
        int base = Optional.ofNullable(llmProperties.getRuntime())
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelDailyQueries)
                .orElse(0);
        if (base > 0) {
            return clamp(base, 1, 20);
        }
        return 2;
    }

    /**
     * 解析交易日批量判断的当前最大并行查询数。
     *
     * <p>配置优先级与搜索/日线相同，硬编码默认值为 50（调用次数杠杆：250 个交易日 → 5 次 tool call）。</p>
     */
    int resolveMaxParallelCalendarQueries() {
        int local = localConfigLoader == null ? 0 : localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelCalendarQueries)
                .orElse(0);
        if (local > 0) {
            return clamp(local, 1, 100);
        }
        int base = Optional.ofNullable(llmProperties.getRuntime())
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelCalendarQueries)
                .orElse(0);
        if (base > 0) {
            return clamp(base, 1, 100);
        }
        return 50;
    }

    /**
     * 解析 getExchangeAssetDaily advanced 模式允许匹配的最大成分股只数。
     *
     * <p>硬编码默认 500；可通过 Nacos 配置 {@code runtime.parallel.maxAdvancedDailyConstituentStocks}
     * 覆盖，最终值钳制在 [1, 1000]。</p>
     */
    private int resolveMaxAdvancedDailyConstituentStocks() {
        int local = localConfigLoader == null ? 0 : localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxAdvancedDailyConstituentStocks)
                .orElse(0);
        if (local > 0) {
            return clamp(local, 1, 1000);
        }
        int base = Optional.ofNullable(llmProperties.getRuntime())
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxAdvancedDailyConstituentStocks)
                .orElse(0);
        if (base > 0) {
            return clamp(base, 1, 1000);
        }
        return 500;
    }

    private int resolveMaxParallelQueriesInAdvancedMode() {
        Integer local = localConfigLoader == null ? null : localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelQueriesInAdvancedMode)
                .orElse(null);
        if (local != null) {
            return clamp(local, 1, 20);
        }
        Integer base = Optional.ofNullable(llmProperties.getRuntime())
                .map(AgentLlmProperties.Runtime::getParallel)
                .map(AgentLlmProperties.Parallel::getMaxParallelQueriesInAdvancedMode)
                .orElse(null);
        if (base != null) {
            return clamp(base, 1, 20);
        }
        return 3;
    }

    private int resolveAdvancedPreviewRows() {
        Integer local = localConfigLoader == null ? null : localConfigLoader.current()
                .map(AgentLlmProperties::getTools)
                .map(AgentLlmProperties.Tools::getMarketData)
                .map(AgentLlmProperties.MarketData::getAdvanced)
                .map(AgentLlmProperties.MarketDataAdvanced::getPreviewRows)
                .orElse(null);
        if (local != null) {
            return clamp(local, 0, 100);
        }
        Integer base = Optional.ofNullable(llmProperties.getTools())
                .map(AgentLlmProperties.Tools::getMarketData)
                .map(AgentLlmProperties.MarketData::getAdvanced)
                .map(AgentLlmProperties.MarketDataAdvanced::getPreviewRows)
                .orElse(null);
        if (base != null) {
            return clamp(base, 0, 100);
        }
        return 10;
    }

    /** 将数值限制在 [min, max] 区间，防止配置错误导致过大或过小的并行限制。 */
    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private String executeAdvancedSearch(String toolName, Map<String, Object> params) {
        try {
            AdvancedSearchRequest request = AdvancedSearchRequest.from(toolName, params, objectMapper);
            if ("searchIndex".equals(toolName) && request.getAssetType() != null && !request.getAssetType().isBlank()) {
                log.info("searchIndex advanced ignores unexpected asset_type={}", request.getAssetType());
            }
            AdvancedSearchEngine engine = new AdvancedSearchEngine(domesticIndexService, domesticListedAssetService, indexCalendarService);
            Map<String, Object> dataset = engine.execute(request, resolveMaxParallelQueriesInAdvancedMode());
            String upstreamError = dataset.get("upstream_error") instanceof String s ? s : null;
            String emptyReason = dataset.get("empty_reason") instanceof String s ? s : null;
            if (upstreamError != null) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("empty_reason", emptyReason == null ? "" : emptyReason);
                return fail(toolName, "UPSTREAM_ERROR", upstreamError, details);
            }
            AdvancedSearchDatasetWriter writer = new AdvancedSearchDatasetWriter(datasetWriter, datasetRegistry, objectMapper);
            AdvancedSearchDatasetWriter.WriteResult writeResult = writer.writeOrReuse(
                    toolName,
                    String.valueOf(dataset.get("asset_type")),
                    request.getCanonicalQuery(),
                    dataset,
                    resolveAdvancedPreviewRows()
            );
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("mode", "advanced");
            data.put("asset_type", dataset.get("asset_type"));
            data.put("row_count", dataset.get("row_count"));
            data.put("dataset_id", writeResult.getDatasetId());
            data.put("dataset_status", writeResult.getDatasetStatus());
            data.put("reused", writeResult.isReused());
            data.put("preview_rows", writeResult.getPreviewRows());
            data.put("preview_limit", resolveAdvancedPreviewRows());
            data.put("conditions_meta", dataset.get("conditions_meta"));
            if (emptyReason != null) {
                data.put("empty_reason", emptyReason);
            }
            if (writeResult.getDatasetId() == null || writeResult.getDatasetId().isBlank()) {
                data.put("dataset", dataset);
            }
            return ok(toolName, data);
        } catch (AdvancedSearchException e) {
            return fail(toolName, e.getCode(), e.getMessage(), Map.of());
        } catch (Exception e) {
            return fail(toolName, "TOOL_ERROR", "Error executing advanced search", Map.of("message", nvl(e.getMessage())));
        }
    }

    private boolean isAdvancedMode(String mode) {
        return "advanced".equalsIgnoreCase(nvl(mode).trim());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildAdvancedParams(String mode, String advancedQuery) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("mode", nvl(mode).trim());
        String raw = nvl(advancedQuery).trim();
        if (raw.startsWith("{")) {
            try {
                Map<String, Object> queryMap = objectMapper.readValue(raw, new TypeReference<Map<String, Object>>() {});
                params.put("advancedQuery", queryMap);
            } catch (Exception e) {
                throw new AdvancedSearchException("INVALID_ARGUMENT", "advancedQuery JSON is invalid.");
            }
        } else if (!raw.isBlank()) {
            throw new AdvancedSearchException("INVALID_ARGUMENT", "advancedQuery must be a JSON object.");
        }
        return params;
    }

    /**
     * 安全读取嵌套 Map：将 {@code Map<?, ?>} 转为 {@code Map<String, Object>}。
     *
     * <p>用于批量聚合时统一 data/error 字段类型，非 Map 输入返回空 Map 避免 NPE。</p>
     */
    Map<String, Object> readNestedMap(Object value) {
        if (value instanceof Map<?, ?> raw) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return out;
        }
        return Map.of();
    }

    /**
     * 安全解析 JSON 字符串为 Map。
     *
     * <p>批量聚合时各单条查询返回的是 JSON 文本，需要先反序列化为 Map 再统一组装。
     * 解析失败返回空 Map，避免单条坏数据导致整个批量结果不可用。</p>
     */
    Map<String, Object> readJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * 实际拉取股票日线并写入 dataset（若启用）。
     *
     * <p>先尝试 {@link DatasetRegistry} 复用已写入的 dataset，未命中再调用
     * domesticStockService。返回统一 {@code {ok,tool,data,error}} 结构。</p>
     */
    private String fetchStockDaily(String tsCode, String startDateStr, String endDateStr, List<String> headers, List<String> optionalColumns) {
        try {
            long startDate = convertToMsTimestamp(startDateStr);
            long endDate = convertToMsTimestamp(endDateStr);
            DomesticStockDailyByTsCodeAndDateRangeRequest request = DomesticStockDailyByTsCodeAndDateRangeRequest.newBuilder()
                    .setTsCode(tsCode)
                    .setStartDate(startDate)
                    .setEndDate(endDate)
                    .addAllIncludeColumns(optionalColumns)
                    .build();
            DomesticStockDailyByTsCodeAndDateRangeResponse response = domesticStockService.getStockDailyByTsCodeAndDateRange(request);
            if (response.getItemsCount() <= 0) {
                if (!stockExists(tsCode)) {
                    return fail("getStockDaily", "ASSET_NOT_FOUND",
                            policy("marketAssetNotFound", Map.of("tsCode", nvl(tsCode))),
                            Map.of("ts_code", tsCode, "start_date", startDateStr, "end_date", endDateStr));
                }
                return fail("getStockDaily", "TIME_SERIES_EMPTY",
                        policy("marketNoDailyData"),
                        Map.of("ts_code", tsCode, "start_date", startDateStr, "end_date", endDateStr));
            }

            if (datasetWriter.isEnabled()) {
                String runId = AgentContext.getRunId();
                String prefix = (runId != null ? runId : "shared") + "-stock";
                String datasetId = datasetWriter.writeDataset("stock_daily", prefix, tsCode, startDateStr, endDateStr, response.getItemsList(), headers, item -> {
                    List<Object> row = new ArrayList<>(Arrays.asList(
                            item.getTsCode(), item.getTradeDate(), item.getOpen(), item.getHigh(), item.getLow(), item.getClose(),
                            item.getPreClose(), item.getChange(), item.getPctChg(), item.getVol(), item.getAmount()
                    ));
                    appendStockDailyOptionalColumns(row, item, optionalColumns);
                    return row;
                });
                if (datasetRegistry.isEnabled()) {
                    datasetRegistry.registerDataset("stock_daily", tsCode, startDateStr, endDateStr, headers, datasetId, response.getItemsCount());
                }
                return ok("getStockDaily", datasetData(
                        tsCode,
                        startDateStr,
                        endDateStr,
                        headers,
                        datasetId,
                        response.getItemsCount(),
                        "created",
                        false,
                        selectDailyResultRows(stockDailyPreviewRows(response.getItemsList(), optionalColumns))
                ));
            }

            List<Map<String, Object>> previewRows = selectDailyResultRows(
                    stockDailyPreviewRows(response.getItemsList(), optionalColumns));
            return ok("getStockDaily", datasetData(
                    tsCode,
                    startDateStr,
                    endDateStr,
                    headers,
                    "",
                    response.getItemsCount(),
                    "inline",
                    false,
                    previewRows
            ));
        } catch (ModelSendBlockedException blocked) {
            // try 内会读取市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail("getStockDaily", "TOOL_ERROR", policy("marketQueryFailure"),
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private List<Map<String, Object>> stockDailyPreviewRows(
            List<DomesticStockDailyItem> items, List<String> optionalColumns) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (DomesticStockDailyItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_code", item.getTsCode());
            row.put("trade_date", item.getTradeDate());
            row.put("open", item.getOpen());
            row.put("high", item.getHigh());
            row.put("low", item.getLow());
            row.put("close", item.getClose());
            row.put("pre_close", item.getPreClose());
            row.put("change", item.getChange());
            row.put("pct_chg", item.getPctChg());
            row.put("vol", item.getVol());
            row.put("amount", item.getAmount());
            for (String column : optionalColumns) {
                switch (column) {
                    case "adj_factor" -> row.put("adj_factor", item.hasAdjFactor() ? item.getAdjFactor() : null);
                    case "valuation" -> row.put("valuation", item.getValuation().isEmpty() ? null : item.getValuation());
                    case "share_turnover" -> row.put("share_turnover",
                            item.getShareTurnover().isEmpty() ? null : item.getShareTurnover());
                    default -> log.warn("Unknown includeColumn in preview: {}", column);
                }
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * 按请求的可选列顺序把指标库新列追加到 dataset 行尾。
     *
     * <p>无值时写 null（不是 0 或空串）：复权因子缺值写 0 会污染下游指标计算，
     * 方法侧与 Python 分析都按缺失值处理。JSONB 两列以原始 JSON 字符串落盘（仓库惯例），方法侧自行转数值。</p>
     */
    private void appendStockDailyOptionalColumns(List<Object> row, DomesticStockDailyItem item, List<String> optionalColumns) {
        for (String column : optionalColumns) {
            switch (column) {
                case "adj_factor" -> row.add(item.hasAdjFactor() ? item.getAdjFactor() : null);
                case "valuation" -> row.add(item.getValuation().isEmpty() ? null : item.getValuation());
                case "share_turnover" -> row.add(item.getShareTurnover().isEmpty() ? null : item.getShareTurnover());
                default -> log.warn("Unknown includeColumn in dataset write: {}", column);
            }
        }
    }

    /**
     * 实际拉取指数日线并写入 dataset（若启用）。
     *
     * <p>逻辑与 {@link #fetchStockDaily} 对称，只是底层 Dubbo 服务换为
     * domesticIndexService，dataset kind 为 {@code "index_daily"}。</p>
     */
    private String fetchIndexDaily(String tsCode, String startDateStr, String endDateStr, List<String> headers, List<String> optionalColumns) {
        try {
            long startDate = convertToMsTimestamp(startDateStr);
            long endDate = convertToMsTimestamp(endDateStr);
            DomesticIndexDailyByTsCodeAndDateRangeRequest request = DomesticIndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                    .setTsCode(tsCode)
                    .setStartDate(startDate)
                    .setEndDate(endDate)
                    .addAllIncludeColumns(optionalColumns)
                    .build();
            DomesticIndexDailyByTsCodeAndDateRangeResponse response = domesticIndexService.getDomesticIndexDailyByTsCodeAndDateRange(request);
            if (response.getItemsCount() <= 0) {
                if (!indexExists(tsCode)) {
                    return fail("getIndexDaily", "ASSET_NOT_FOUND",
                            policy("marketAssetNotFound", Map.of("tsCode", nvl(tsCode))),
                            Map.of("ts_code", tsCode, "start_date", startDateStr, "end_date", endDateStr));
                }
                return fail("getIndexDaily", "TIME_SERIES_EMPTY",
                        policy("marketNoDailyData"),
                        Map.of("ts_code", tsCode, "start_date", startDateStr, "end_date", endDateStr));
            }

            if (datasetWriter.isEnabled()) {
                String runId = AgentContext.getRunId();
                String prefix = (runId != null ? runId : "shared") + "-index";
                String datasetId = datasetWriter.writeDataset("index_daily", prefix, tsCode, startDateStr, endDateStr, response.getItemsList(), headers, item -> {
                    List<Object> row = new ArrayList<>(Arrays.asList(
                            item.getTsCode(),
                            indexDailyValue(item, "trade_date", item.getTradeDate()),
                            indexDailyValue(item, "open", item.hasOpen() ? item.getOpen() : null),
                            indexDailyValue(item, "high", item.hasHigh() ? item.getHigh() : null),
                            indexDailyValue(item, "low", item.hasLow() ? item.getLow() : null),
                            indexDailyValue(item, "close", item.getClose()),
                            indexDailyValue(item, "pre_close", item.getPreClose()),
                            indexDailyValue(item, "change", item.getChange()),
                            indexDailyValue(item, "pct_chg", item.getPctChg()),
                            indexDailyValue(item, "vol", item.hasVol() ? item.getVol() : null),
                            indexDailyValue(item, "amount", item.hasAmount() ? item.getAmount() : null)
                    ));
                    appendIndexDailyOptionalColumns(row, item, optionalColumns);
                    return row;
                });
                if (datasetRegistry.isEnabled()) {
                    datasetRegistry.registerDataset("index_daily", tsCode, startDateStr, endDateStr, headers, datasetId, response.getItemsCount());
                }
                Map<String, Object> data = datasetData(
                        tsCode,
                        startDateStr,
                        endDateStr,
                        headers,
                        datasetId,
                        response.getItemsCount(),
                        "created",
                        false,
                        selectDailyResultRows(indexDailyPreviewRows(response.getItemsList(), optionalColumns))
                );
                attachIndexDailyMissingSummary(data, response.getItemsList());
                return ok("getIndexDaily", data);
            }

            List<Map<String, Object>> previewRows = selectDailyResultRows(
                    indexDailyPreviewRows(response.getItemsList(), optionalColumns));
            Map<String, Object> data = datasetData(
                    tsCode,
                    startDateStr,
                    endDateStr,
                    headers,
                    "",
                    response.getItemsCount(),
                    "inline",
                    false,
                    previewRows
            );
            attachIndexDailyMissingSummary(data, response.getItemsList());
            return ok("getIndexDaily", data);
        } catch (ModelSendBlockedException blocked) {
            // try 内会读取市场政策正文，发送阻止异常必须原样上抛，不能退化成普通工具失败。
            throw blocked;
        } catch (Exception e) {
            return fail("getIndexDaily", "TOOL_ERROR", policy("marketQueryFailure"),
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private Object indexDailyValue(DomesticIndexDailyItem item, String field, Object value) {
        return item.getMissingFieldsList().contains(field) ? null : value;
    }

    private List<Map<String, Object>> indexDailyPreviewRows(
            List<DomesticIndexDailyItem> items, List<String> optionalColumns) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (DomesticIndexDailyItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_code", item.getTsCode());
            row.put("trade_date", item.getTradeDate());
            row.put("open", indexDailyValue(item, "open", item.hasOpen() ? item.getOpen() : null));
            row.put("high", indexDailyValue(item, "high", item.hasHigh() ? item.getHigh() : null));
            row.put("low", indexDailyValue(item, "low", item.hasLow() ? item.getLow() : null));
            row.put("close", indexDailyValue(item, "close", item.getClose()));
            row.put("pre_close", indexDailyValue(item, "pre_close", item.getPreClose()));
            row.put("change", indexDailyValue(item, "change", item.getChange()));
            row.put("pct_chg", indexDailyValue(item, "pct_chg", item.getPctChg()));
            row.put("vol", indexDailyValue(item, "vol", item.hasVol() ? item.getVol() : null));
            row.put("amount", indexDailyValue(item, "amount", item.hasAmount() ? item.getAmount() : null));
            for (String column : optionalColumns) {
                switch (column) {
                    case "pe_ttm" -> row.put("pe_ttm", item.hasPeTtm() ? item.getPeTtm() : null);
                    case "pb" -> row.put("pb", item.hasPb() ? item.getPb() : null);
                    default -> log.warn("Unknown index includeColumn in preview: {}", column);
                }
            }
            rows.add(row);
        }
        return rows;
    }

    private List<Map<String, Object>> exchangeAssetDailyPreviewRows(
            List<ListedAssetDailyItem> items,
            boolean hasAdjFactor,
            Map<Long, Double> adjFactorMap) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ListedAssetDailyItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_code", item.getTsCode());
            row.put("trade_date", item.getTradeDate());
            row.put("open", item.getOpen());
            row.put("high", item.getHigh());
            row.put("low", item.getLow());
            row.put("close", item.getClose());
            if (item.hasPreClose()) {
                row.put("pre_close", item.getPreClose());
            }
            if (item.hasChange()) {
                row.put("change", item.getChange());
            }
            if (item.hasPctChg()) {
                row.put("pct_chg", item.getPctChg());
            }
            if (item.hasVol()) {
                row.put("vol", item.getVol());
            }
            if (item.hasAmount()) {
                row.put("amount", item.getAmount());
            }
            if (hasAdjFactor) {
                row.put("adj_factor", adjFactorMap.get(item.getTradeDate()));
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * 按请求的可选列顺序把指数估值列追加到 dataset 行尾。
     *
     * <p>pe_ttm/pb 来自指数每日指标表（服务层按交易日拼入）：proto optional + has() 判缺，
     * 无值写 null 不写 0；请求了但缺值时服务端会把列名计入 missingFields，
     * 由 {@link #attachIndexDailyMissingSummary} 汇总成 data_quality_note。</p>
     */
    private void appendIndexDailyOptionalColumns(List<Object> row, DomesticIndexDailyItem item, List<String> optionalColumns) {
        for (String column : optionalColumns) {
            switch (column) {
                case "pe_ttm" -> row.add(item.hasPeTtm() ? item.getPeTtm() : null);
                case "pb" -> row.add(item.hasPb() ? item.getPb() : null);
                default -> log.warn("Unknown index includeColumn in dataset write: {}", column);
            }
        }
    }

    private void attachIndexDailyMissingSummary(Map<String, Object> data, List<DomesticIndexDailyItem> items) {
        Map<String, Integer> missingCounts = new LinkedHashMap<>();
        for (DomesticIndexDailyItem item : items) {
            for (String field : item.getMissingFieldsList()) {
                missingCounts.merge(field, 1, Integer::sum);
            }
        }
        boolean hasMissing = !missingCounts.isEmpty();
        data.put("has_missing_values", hasMissing);
        if (hasMissing) {
            data.put("missing_fields_summary", missingCounts);
            data.put("data_quality_note",
                    policy("marketMissingValueAdvice"));
        }
    }

    private boolean stockExists(String tsCode) {
        try {
            DomesticStockInfoByTsCodeRequest request = DomesticStockInfoByTsCodeRequest.newBuilder()
                    .setTsCode(nvl(tsCode))
                    .build();
            return domesticStockService.getStockInfoByTsCode(request).hasItem();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean indexExists(String tsCode) {
        try {
            DomesticIndexInfoByTsCodeRequest request = DomesticIndexInfoByTsCodeRequest.newBuilder()
                    .setTsCode(nvl(tsCode))
                    .build();
            return domesticIndexService.getDomesticIndexInfoByTsCode(request).hasItem();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 构造包含 dataset 元信息的标准化数据响应体。
     *
     * <p>dataset 是 MarketDataTools 的核心设计：大体积查询结果（日线、财务数据等）不直接塞满 LLM 上下文，
     * 而是写入持久化存储后返回 {@code dataset_id}。后续 todo 或 DAG 下游节点可以通过 {@link DatasetRegistry}
     * 查询并复用已写入的 dataset，避免重复查询外部服务。</p>
     *
     * <p>source 字段含义：
     * <ul>
     *   <li>{@code "reused"} — 命中 {@link DatasetRegistry} 缓存，直接返回已有 dataset_id；</li>
     *   <li>{@code "created"} — 新写入 dataset，返回新生成的 dataset_id；</li>
     *   <li>{@code "inline"} — dataset 写入未启用，直接在响应中嵌入少量预览行（通常最多 20 行）。</li>
     * </ul></p>
     */
    static List<Map<String, Object>> selectDailyResultRows(List<Map<String, Object>> allRows) {
        if (allRows == null || allRows.isEmpty()) {
            return List.of();
        }
        if (allRows.size() <= DAILY_FULL_BODY_ROW_LIMIT) {
            return List.copyOf(allRows);
        }
        return List.copyOf(allRows.subList(0, Math.min(DAILY_PREVIEW_ROW_LIMIT, allRows.size())));
    }

    Map<String, Object> datasetData(String tsCode,
                                            String startDate,
                                            String endDate,
                                            List<String> fields,
                                            String datasetId,
                                            int rows,
                                            String source,
                                            boolean cacheHit,
                                            List<Map<String, Object>> previewRows) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ts_code", tsCode);
        data.put("start_date", startDate);
        data.put("end_date", endDate);
        data.put("rows", rows);
        data.put("fields", fields);
        data.put("source", source);
        data.put("cache_hit", cacheHit);
        data.put("dataset_id", nvl(datasetId));
        data.put("dataset_ids", datasetId == null || datasetId.isBlank() ? List.of() : List.of(datasetId));
        putRunLevelDatasetNumber(data, datasetId);
        if (previewRows != null && !previewRows.isEmpty()) {
            data.put("preview_rows", previewRows);
        }
        return data;
    }

    /**
     * 在 {@code datasetData} 同一层写入本轮登记表里的运行内编号。
     * 登记表未装配、当前没有运行、或该 {@code dataset_id} 尚未登记时省略字段。
     */
    private void putRunLevelDatasetNumber(Map<String, Object> data, String datasetId) {
        if (data == null || datasetId == null || datasetId.isBlank() || agentRunDatasetRegistry == null) {
            return;
        }
        String runId = AgentContext.getRunId();
        if (runId == null || runId.isBlank()) {
            return;
        }
        try {
            Optional<Integer> number = agentRunDatasetRegistry.resolveDatasetNumber(runId, datasetId);
            if (number.isPresent()) {
                data.put("agent_run_dataset_id", number.get());
            }
        } catch (RuntimeException ignored) {
            // 编号查询失败时省略字段，取数结果本身仍返回。
        }
    }

    Map<String, Object> datasetDataFromMeta(String tsCode,
                                                    String requestedStartDate,
                                                    String requestedEndDate,
                                                    List<String> fields,
                                                    DatasetRegistry.DatasetMeta meta) {
        return datasetData(
                tsCode,
                firstNonBlankString(meta.getStartDate(), requestedStartDate),
                firstNonBlankString(meta.getEndDate(), requestedEndDate),
                fields,
                meta.getDatasetId(),
                meta.getRowCount(),
                "reused",
                true,
                previewRowsFromPersistedDataset(meta)
        );
    }

    /**
     * 复用已落盘表格时，按与新建路径相同的规则截取预览：不超过 100 行返回全量，不少于 101 行返回前 10 行。
     * 只按行读取表头加最多 101 条数据行，不为预览把整张表复制到内存。
     * 文件缺失或读失败时不写入预览，取数结果本身仍返回 {@code dataset_id} 与行数。
     */
    List<Map<String, Object>> previewRowsFromPersistedDataset(DatasetRegistry.DatasetMeta meta) {
        Path csvPath = persistedDatasetCsv(meta);
        if (csvPath == null || !Files.isRegularFile(csvPath)) {
            return List.of();
        }
        try (BufferedReader reader = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8)) {
            String headerLine = reader.readLine();
            if (headerLine == null || headerLine.isBlank()) {
                return List.of();
            }
            List<String> headers = parseCsvLine(headerLine);
            List<Map<String, Object>> rows = new ArrayList<>();
            int readCap = DAILY_FULL_BODY_ROW_LIMIT + 1;
            String line;
            while (rows.size() < readCap && (line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> values = parseCsvLine(line);
                Map<String, Object> row = new LinkedHashMap<>();
                for (int column = 0; column < headers.size(); column++) {
                    String header = headers.get(column);
                    String raw = column < values.size() ? values.get(column) : "";
                    row.put(header, coerceDailyCsvValue(header, raw));
                }
                rows.add(row);
            }
            return selectDailyResultRows(rows);
        } catch (Exception failure) {
            log.warn("Failed to read reused dataset preview from {}", csvPath, failure);
            return List.of();
        }
    }

    private static Path persistedDatasetCsv(DatasetRegistry.DatasetMeta meta) {
        if (meta == null || meta.getPath() == null || meta.getPath().isBlank()) {
            return null;
        }
        String fileName = meta.getDataFileName();
        if (fileName == null || fileName.isBlank()) {
            String datasetId = meta.getDatasetId();
            fileName = (datasetId == null || datasetId.isBlank() ? "data" : datasetId) + ".csv";
        }
        return Path.of(meta.getPath()).resolve(fileName);
    }

    static List<String> parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < line.length(); index++) {
            char ch = line.charAt(index);
            if (quoted) {
                if (ch == '"') {
                    if (index + 1 < line.length() && line.charAt(index + 1) == '"') {
                        current.append('"');
                        index++;
                    } else {
                        quoted = false;
                    }
                } else {
                    current.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                fields.add(current.toString());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        fields.add(current.toString());
        return fields;
    }

    private static Object coerceDailyCsvValue(String header, String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        if ("trade_date".equals(header) || "vol".equals(header)) {
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException ignored) {
                return raw;
            }
        }
        if (List.of("open", "high", "low", "close", "pre_close", "change", "pct_chg", "amount",
                "adj_close", "div_cash", "split_factor", "volume",
                "nav_date", "unit_nav", "accum_nav", "adj_nav").contains(header)) {
            try {
                return Double.parseDouble(raw);
            } catch (NumberFormatException ignored) {
                return raw;
            }
        }
        return raw;
    }

    long convertToMsTimestamp(String dateStr) {
        if (dateStr == null) {
            return -1;
        }
        String raw = dateStr.trim();
        if (raw.isEmpty()) {
            return -1;
        }
        if (raw.matches("\\d{13}")) {
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        Long converted = DateConvertUtils.convertDateStrToLong(raw, "yyyyMMdd");
        if (converted == null || converted <= 0) {
            return -1;
        }
        return converted;
    }

    long convertToMsTimestamp(String dateStr, ZoneId zone) {
        if (zone == null) {
            return convertToMsTimestamp(dateStr);
        }
        if (dateStr == null) {
            return -1;
        }
        String raw = dateStr.trim();
        if (raw.isEmpty()) {
            return -1;
        }
        if (raw.matches("\\d{13}")) {
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        String compact = compactDate(raw);
        if (!compact.matches("\\d{8}")) {
            return -1;
        }
        try {
            LocalDate date = LocalDate.parse(compact, BASIC_DATE_FORMATTER);
            return date.atStartOfDay(zone).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return -1;
        }
    }

    long convertStrictDateToMsTimestamp(String dateStr) {
        if (dateStr == null || dateStr.isBlank()) {
            return -1;
        }
        Long converted = DateConvertUtils.convertDateStrToLong(dateStr, "yyyyMMdd");
        if (converted == null || converted <= 0) {
            return -1;
        }
        return converted;
    }

    String normalizeStrictDate(String raw) {
        if (raw == null) {
            return "";
        }
        String date = raw.trim();
        if (!date.matches("\\d{8}")) {
            return "";
        }
        try {
            LocalDate.parse(date, BASIC_DATE_FORMATTER);
            return date;
        } catch (DateTimeParseException e) {
            return "";
        }
    }

    String normalizeExchange(String exchange) {
        String normalized = nvl(exchange).trim();
        if (normalized.isEmpty()) {
            return "SSE";
        }
        return normalized.toUpperCase(Locale.ROOT);
    }

    String compactDate(String raw) {
        if (raw == null) {
            return "";
        }
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() >= 8) {
            return digits.substring(0, 8);
        }
        return raw.trim();
    }

    /**
     * 构造统一响应 JSON。
     * <p>响应包含 ok、tool、data 和 error 字段，供节点执行器统一解析。</p>
     */
    String ok(String tool, Map<String, Object> data) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("tool", tool);
        payload.put("data", data == null ? Map.of() : data);
        payload.put("error", null);
        return writeJson(payload);
    }

    /**
     * 构造失败响应的 JSON 字符串。
     *
     * <p>统一错误格式：{@code {ok: false, tool, data: {}, error: {code, message, details[, category]}}}。
     * 错误码是结构化字符串（如 BATCH_LIMIT_EXCEEDED / INVALID_ARGUMENT / NO_DATA / TOOL_ERROR），
     * 不是 HTTP 状态码，便于 FailureMapper 做分类和前端展示。失败类别 {@code category} 按码兜底解析
     * （构造点已知更细事实时经全参重载显式覆盖）；查询无记录类（NO_DATA 等）不属四类工具故障，
     * 不写该字段。</p>
     */
    String fail(String tool, String code, String message, Map<String, Object> details) {
        return failValue(tool, code, nvl(message), details, null);
    }

    /** 带失败类别的失败响应构造；{@code category} 传 null 时按 {@link ToolFailureCategory#of(String)} 兜底。 */
    String fail(String tool, String code, String message, Map<String, Object> details,
                ToolFailureCategory category) {
        return failValue(tool, code, nvl(message), details, category);
    }

    private String failValue(String tool, String code, Object message, Map<String, Object> details,
                             ToolFailureCategory category) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", nvl(code));
        error.put("message", message);
        error.put("details", details == null ? Map.of() : details);
        ToolFailureCategory.putCategoryIfResolved(error, code, category);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("tool", tool);
        payload.put("data", Map.of());
        payload.put("error", error);
        return writeJson(payload);
    }

    /**
     * 将工具响应对象序列化为 JSON 字符串。
     *
     * <p>市场政策正文在构造阶段已取成普通字符串，这里只做 JSON 编码。
     * 序列化失败时返回兜底错误 JSON（JSON_SERIALIZE_ERROR），确保即使序列化异常
     * 也不会抛出未处理异常导致工具调用链中断。</p>
     */
    private String writeJson(Object payload) {
        var actual = MarketDataPromptPolicy.materialize(payload);
        try {
            return objectMapper.writeValueAsString(actual.value());
        } catch (Exception failure) {
            return "{\"ok\":false,\"tool\":\"unknown\",\"error\":{\"code\":\"JSON_SERIALIZE_ERROR\",\"message\":\""
                    + escapeJson(nvl(failure.getMessage())) + "\"}}";
        }
    }

    String policy(String fragment) { return policy(fragment, Map.of()); }

    String policy(String fragment, Map<String, String> facts) {
        if (promptPolicy == null) {
            throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING,
                    "市场工具结果缺少原根政策读取组件");
        }
        return promptPolicy.read(fragment, facts).text();
    }

    private record ResultRow(Map<String, Object> row) { }

    String nvl(String text) {
        return text == null ? "" : text;
    }

    private String firstNonBlankString(Object... values) {
        if (values == null) {
            return "";
        }
        for (Object value : values) {
            if (value == null) {
                continue;
            }
            String text = String.valueOf(value);
            if (!text.isBlank()) {
                return text;
            }
        }
        return "";
    }

    private String escapeJson(String text) {
        return nvl(text)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    /**
     * 解析 assetTypes 参数为规范化集合。
     *
     * <p>支持逗号或 {@code |} 分隔；未指定时默认覆盖全部四类资产（stock/etf/index/off_exchange_fund）。
     * 使用 {@link LinkedHashSet} 保留顺序并去重，使查询顺序与传入顺序一致。</p>
     */
    private LinkedHashSet<String> parseAssetTypes(String assetTypes) {
        LinkedHashSet<String> types = new LinkedHashSet<>();
        String raw = nvl(assetTypes).trim();
        if (raw.isBlank()) {
            types.add("stock");
            types.add("etf");
            types.add("index");
            types.add("off_exchange_fund");
            return types;
        }
        for (String part : raw.split("[,|]")) {
            String normalized = normalizeAssetType(part);
            if (!normalized.isBlank()) {
                types.add(normalized);
            }
        }
        if (types.isEmpty()) {
            types.add("stock");
            types.add("etf");
            types.add("index");
            types.add("off_exchange_fund");
        }
        return types;
    }

    /**
     * 将常见别名归一化为标准资产类型。
     *
     * <p>例如 fund / off_exchange / offexchangefund 统一映射为
     * {@code off_exchange_fund}，提高 LLM 输出稍不标准时的容错性。</p>
     */
    private String normalizeAssetType(String assetType) {
        String type = nvl(assetType).trim().toLowerCase();
        return switch (type) {
            case "stock", "etf", "index", "off_exchange_fund", "us_stock", "us_fund", "fx", "crypto" -> type;
            case "fund", "off_exchange", "offexchangefund" -> "off_exchange_fund";
            default -> type;
        };
    }

    private String validateMarketScope(String marketScope) {
        String raw = nvl(marketScope).trim();
        if (raw.isEmpty()) {
            return null;
        }
        String normalized = raw.toLowerCase(Locale.ROOT);
        if ("cn".equals(normalized) || "us".equals(normalized) || "all".equals(normalized)
                || "domestic".equals(normalized)) {
            return null;
        }
        return fail("searchAssetInfo", "INVALID_ARGUMENT",
                "marketScope must be cn, us, all, or domestic",
                Map.of("marketScope", raw));
    }

    private String normalizeMarketScope(String marketScope) {
        String raw = nvl(marketScope).trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty() || "domestic".equals(raw) || "cn".equals(raw)) {
            return "cn";
        }
        return raw;
    }

    private String reportMarketScope(String scope) {
        if ("cn".equals(scope)) {
            return "domestic";
        }
        return scope;
    }

    private boolean includesCnMarket(String scope) {
        return "cn".equals(scope) || "all".equals(scope);
    }

    private boolean includesUsMarket(String scope) {
        return "us".equals(scope) || "all".equals(scope);
    }

    boolean isUsExchange(String exchange) {
        String normalized = nvl(exchange).trim().toUpperCase(Locale.ROOT);
        return "NYSE".equals(normalized) || "NASDAQ".equals(normalized);
    }

    /**
     * 合并单资产类型的搜索结果到统一列表，并记录局部错误。
     *
     * <p>searchAssetInfo 需要在股票/ETF/指数/场外基金之间聚合结果，
     * 本方法把每次子搜索的 items 打上 {@code asset_type} 标签后合并，
     * 失败的子搜索记入 {@code partial_errors} 而不是直接让整个查询失败。</p>
     */
    private void mergeSearchItems(List<Map<String, Object>> items,
                                  List<Map<String, Object>> partialErrors,
                                  String query,
                                  String assetType,
                                  String responseJson) {
        Map<String, Object> payload = readJsonMap(responseJson);
        if (Boolean.TRUE.equals(payload.get("ok"))) {
            Map<String, Object> data = readNestedMap(payload.get("data"));
            Object rawItems = data.get("items");
            if (rawItems instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> row) {
                        Map<String, Object> enriched = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> entry : row.entrySet()) {
                            enriched.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                        enriched.put("asset_type", assetType);
                        items.add(enriched);
                    }
                }
            }
            return;
        }
        Map<String, Object> error = readNestedMap(payload.get("error"));
        partialErrors.add(Map.of(
                "asset_type", assetType,
                "query", nvl(query),
                "code", nvl(String.valueOf(error.getOrDefault("code", "TOOL_ERROR"))),
                "message", nvl(String.valueOf(error.getOrDefault("message", "search failed")))
        ));
    }

    /** 构造服务不可用错误响应，当底层 Dubbo 服务未部署或不可用时使用。 */
    private String serviceUnavailable(String tool, String message) {
        return fail(tool, "SERVICE_UNAVAILABLE", message, Map.of());
    }

    /**
     * 判断 ETF 复权因子查询是否启用。
     *
     * <p>配置来源：Nacos 热加载 {@code agent.llm.runtime.execution.adjFactorEnabled}
     * 优先，fallback 到 application.yml，默认 false。</p>
     */
    boolean isAdjFactorEnabled() {
        Boolean local = localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getExecution)
                .map(AgentLlmProperties.Execution::getAdjFactorEnabled)
                .orElse(null);
        if (local != null) {
            return local;
        }
        if (llmProperties.getRuntime() != null && llmProperties.getRuntime().getExecution() != null) {
            Boolean enabled = llmProperties.getRuntime().getExecution().getAdjFactorEnabled();
            if (enabled != null) {
                return enabled;
            }
        }
        return false;
    }

    /**
     * 查询上市公司财务报表数据（利润表/资产负债表/现金流量表/业绩快报）。
     *
     * <p><b>参数约束</b>：必须使用 startPeriod / endPeriod（YYYYMMDD），
     * 禁止使用 period / year / quarter 等替代参数，否则会被显式拒绝。
     * 查询结果写入 dataset 并返回 {@code dataset_id}，便于后续 executePython 做财务分析。</p>
     */
    @Tool
    public String getFinancialReport(String tsCode, String reportType, String startPeriod, String endPeriod) {
        return new MarketDataFinancialTools(domesticStockService, datasetWriter, datasetRegistry, this)
                .getFinancialReport(tsCode, reportType, startPeriod, endPeriod);
    }

    private void putReadableProtoItem(Map<String, Object> data, MessageOrBuilder item) {
        if (data == null || item == null) {
            return;
        }
        try {
            String json = JsonFormat.printer()
                    .preservingProtoFieldNames()
                    .omittingInsignificantWhitespace()
                    .print(item);
            Map<String, Object> itemMap = objectMapper.readValue(
                    json,
                    new TypeReference<LinkedHashMap<String, Object>>() {}
            );
            data.put("item", itemMap);
            data.put("item_text", objectMapper.writeValueAsString(itemMap));
        } catch (Exception e) {
            data.put("item_text", decodeProtoText(item.toString()));
        }
    }

    private String decodeProtoText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder result = new StringBuilder(text.length());
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < text.length();) {
            if (i + 3 < text.length()
                    && text.charAt(i) == '\\'
                    && isOctalDigit(text.charAt(i + 1))
                    && isOctalDigit(text.charAt(i + 2))
                    && isOctalDigit(text.charAt(i + 3))) {
                bytes.write(Integer.parseInt(text.substring(i + 1, i + 4), 8));
                i += 4;
                continue;
            }
            flushDecodedBytes(result, bytes);
            result.append(text.charAt(i));
            i++;
        }
        flushDecodedBytes(result, bytes);
        return result.toString();
    }

    private boolean isOctalDigit(char c) {
        return c >= '0' && c <= '7';
    }

    private void flushDecodedBytes(StringBuilder result, java.io.ByteArrayOutputStream bytes) {
        if (bytes.size() <= 0) {
            return;
        }
        result.append(bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
        bytes.reset();
    }

    /**
     * advanced 日线拉取结果封装：合并后的日线 items 与上游错误列表。
     */
    private static final class AdvancedDailyFetchResult {
        private final List<DomesticStockDailyItem> items;
        private final List<String> errors;

        AdvancedDailyFetchResult(List<DomesticStockDailyItem> items, List<String> errors) {
            this.items = items;
            this.errors = errors;
        }

        List<DomesticStockDailyItem> items() {
            return items;
        }

        List<String> errors() {
            return errors;
        }
    }

    /**
     * 为多个股票代码拉取日线数据并合并为一个 item 列表。
     *
     * <p>每个股票并发调用 domesticStockService；单只股票无数据不算整体失败，但会记录到 errors。
     * 调用方应检查 errors 与 items 是否都为空。</p>
     */
    private AdvancedDailyFetchResult fetchStockDailyForCodes(List<String> stockCodes,
                                                             String startDateStr,
                                                             String endDateStr) {
        if (stockCodes == null || stockCodes.isEmpty()) {
            return new AdvancedDailyFetchResult(List.of(), List.of());
        }
        long startMs = convertToMsTimestamp(startDateStr);
        long endMs = convertToMsTimestamp(endDateStr);
        int maxConcurrency = Math.max(1, resolveMaxParallelDailyQueries());
        Semaphore semaphore = new Semaphore(maxConcurrency);
        ExecutorService executor = Executors.newFixedThreadPool(maxConcurrency);
        try {
            List<CompletableFuture<AdvancedDailyFetchResult>> futures = stockCodes.stream()
                    .map(code -> supplyAsyncWithAgentContext(() -> {
                        List<String> errors = new ArrayList<>();
                        boolean acquired = false;
                        try {
                            semaphore.acquire();
                            acquired = true;
                            DomesticStockDailyByTsCodeAndDateRangeRequest request =
                                    DomesticStockDailyByTsCodeAndDateRangeRequest.newBuilder()
                                            .setTsCode(code)
                                            .setStartDate(startMs)
                                            .setEndDate(endMs)
                                            .build();
                            DomesticStockDailyByTsCodeAndDateRangeResponse response =
                                    domesticStockService.getStockDailyByTsCodeAndDateRange(request);
                            return new AdvancedDailyFetchResult(response.getItemsList(), errors);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            errors.add(code + ": interrupted");
                            return new AdvancedDailyFetchResult(List.of(), errors);
                        } catch (Exception e) {
                            errors.add(code + ": " + nvl(e.getMessage()));
                            return new AdvancedDailyFetchResult(List.of(), errors);
                        } finally {
                            if (acquired) {
                                semaphore.release();
                            }
                        }
                    }, executor))
                    .toList();

            List<DomesticStockDailyItem> allItems = new ArrayList<>();
            List<String> allErrors = new ArrayList<>();
            for (CompletableFuture<AdvancedDailyFetchResult> future : futures) {
                AdvancedDailyFetchResult result = future.join();
                allItems.addAll(result.items());
                allErrors.addAll(result.errors());
            }
            return new AdvancedDailyFetchResult(allItems, allErrors);
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
        }
    }

    /**
     * 将 advanced 日线拉取结果写入 dataset 并注册到 registry，返回 dataset_id。
     *
     * <p>dataset kind 使用 {@code stock_daily_advanced}，与单股 {@code stock_daily} 区分。
     * 内部使用稳定的 group identity（{@code group_<digest>}）作为 writer 的 tsCode 和
     * registry 的查询 key，避免不同查询条件/成员集合意外共享同一路径。返回的
     * {@code dataset_id} 由 {@link DatasetWriter} 生成（格式含 runId 前缀和 UUID），
     * 与内部 group identity 是不同概念。</p>
     *
     * <p>调用方在写入前按同一 {@code stableTsCode} 查询登记表；命中则跳过本方法。
     * stable identity 让写盘与登记指向同一路径。</p>
     */
    private String writeAdvancedDailyDataset(String datasetKind,
                                             Map<String, Object> canonicalQuery,
                                             List<String> stockCodes,
                                             String startDateStr,
                                             String endDateStr,
                                             List<String> headers,
                                             List<DomesticStockDailyItem> items) {
        if (!datasetWriter.isEnabled()) {
            return "";
        }
        // 稳定的 group identity：对确定性序列化后的完整 canonicalQuery + 去重排序 stockCodes 做 SHA-256 digest
        String stableTsCode = buildAdvancedStableIdentity(canonicalQuery, stockCodes);

        String runId = AgentContext.getRunId();
        // prefix 保留 runId 用于文件路径追踪和人工排查
        String prefix = (runId != null ? runId : "unknown") + "-advanced-" + summarizeAdvancedQuery(canonicalQuery);
        String datasetId = datasetWriter.writeDataset(datasetKind, prefix, stableTsCode, startDateStr, endDateStr, items, headers, item -> Arrays.asList(
                item.getTsCode(), item.getTradeDate(), item.getOpen(), item.getHigh(), item.getLow(), item.getClose(),
                item.getPreClose(), item.getChange(), item.getPctChg(), item.getVol(), item.getAmount()
        ));

        if (datasetId != null && !datasetId.isBlank() && datasetRegistry.isEnabled()) {
            datasetRegistry.registerDataset(datasetKind, stableTsCode, startDateStr, endDateStr, headers, datasetId, items.size());
        }
        return datasetId;
    }

    private Map<String, Object> advancedDailyResponse(Map<String, Object> data,
                                                      List<String> stockCodes,
                                                      AdvancedSearchRequest request,
                                                      int rowCount) {
        data.put("mode", "advanced");
        data.put("asset_type", "stock");
        data.put("row_count", rowCount);
        data.put("matched_stocks", stockCodes);
        data.put("matched_stock_count", stockCodes.size());
        data.put("conditions_meta", request.getCanonicalQuery().get("conditions"));
        return data;
    }

    /**
     * 把当前 run 级 {@link AgentContext} 传进批量查询工作线程。
     *
     * <p>Dataset 写入和 {@link DatasetRegistry} 事件发布都依赖 ThreadLocal 中的 runId。
     * 直接使用 {@link CompletableFuture#supplyAsync(Supplier)} 时，公共线程池看不到调用线程
     * 的上下文，于是新 dataset 会被错误命名为 {@code shared-*}，也不会发布
     * {@code DatasetPersistedEvent}；随后 manifest 虽注册成功，却没有可挂载的成员 dataset。
     * 所有批量查询统一通过本方法，避免搜索、日线和 advanced 路径再次出现同类漂移。</p>
     */
    <T> CompletableFuture<T> supplyAsyncWithAgentContext(Supplier<T> supplier) {
        AgentContext.ContextSnapshot snapshot = AgentContext.captureRunContext();
        return CompletableFuture.supplyAsync(() -> callWithAgentContext(snapshot, supplier));
    }

    private <T> CompletableFuture<T> supplyAsyncWithAgentContext(Supplier<T> supplier,
                                                                  ExecutorService executor) {
        AgentContext.ContextSnapshot snapshot = AgentContext.captureRunContext();
        return CompletableFuture.supplyAsync(() -> callWithAgentContext(snapshot, supplier), executor);
    }

    private <T> T callWithAgentContext(AgentContext.ContextSnapshot snapshot, Supplier<T> supplier) {
        AgentContext.clear();
        AgentContext.restoreRunContext(snapshot);
        try {
            return supplier.get();
        } finally {
            // 公共/复用线程池必须清理，避免把当前 run 泄漏给下一批任务。
            AgentContext.clear();
        }
    }

    /**
     * 对完整 canonicalQuery + 去重排序后的 stockCodes 做 SHA-256 digest，生成稳定 identity。
     * 输出格式：{@code group_<前16位hex>}，只使用写盘允许的字符，保证 writer 与 registry 的路径身份一致。
     *
     * <p>canonicalQuery 使用 ObjectMapper 递归确定性序列化（map 所有层级 key 排序、
     * list 保序、scalar 按 JSON 编码），确保嵌套结构的变化也能反映到 digest 中。</p>
     */
    private String buildAdvancedStableIdentity(Map<String, Object> canonicalQuery, List<String> stockCodes) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            // 1. 递归确定性序列化 canonicalQuery（ObjectMapper 会递归排序所有 map 的 key）
            if (canonicalQuery != null && !canonicalQuery.isEmpty()) {
                byte[] canonicalBytes = objectMapper.writeValueAsBytes(canonicalizeForDigest(canonicalQuery));
                digest.update(canonicalBytes);
            }
            // 2. 序列化去重排序后的 stockCodes
            List<String> dedupedSortedCodes = stockCodes == null ? List.of() : stockCodes.stream()
                    .filter(c -> c != null && !c.isBlank())
                    .distinct()
                    .sorted(Comparator.naturalOrder())
                    .toList();
            for (String code : dedupedSortedCodes) {
                digest.update(code.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            byte[] hashed = digest.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(8, hashed.length); i++) {
                sb.append(String.format("%02x", hashed[i]));
            }
            return "group_" + sb;
        } catch (Exception e) {
            // 摘要降级时也只使用写盘允许的字符，避免负号导致登记路径与产物不一致。
            String fallback = summarizeAdvancedQuery(canonicalQuery) + "-" + (stockCodes == null ? 0 : stockCodes.size());
            return "group_" + Integer.toUnsignedString(fallback.hashCode(), 16);
        }
    }

    /**
     * 将 canonicalQuery 转换为适合 digest 的确定性结构：递归排序所有 map 的 key，
     * 过滤 null/blank scalar，保留 list 顺序。
     */
    @SuppressWarnings("unchecked")
    private Object canonicalizeForDigest(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new java.util.TreeMap<>();
            map.forEach((k, v) -> {
                String key = k == null ? "" : String.valueOf(k);
                sorted.put(key, canonicalizeForDigest(v));
            });
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream()
                    .map(this::canonicalizeForDigest)
                    .filter(v -> {
                        if (v == null) return false;
                        if (v instanceof String s) return !s.isBlank();
                        return true;
                    })
                    .toList();
        }
        if (value instanceof String s) {
            return s.trim();
        }
        return value;
    }

    /**
     * 生成 advanced query 的简短摘要，用于 dataset 前缀（避免过长的 JSON 串）。
     */
    private String summarizeAdvancedQuery(Map<String, Object> canonicalQuery) {
        Object conditions = canonicalQuery == null ? null : canonicalQuery.get("conditions");
        if (!(conditions instanceof List<?> list) || list.isEmpty()) {
            return "mixed";
        }
        List<String> parts = new ArrayList<>();
        for (Object raw : list) {
            if (!(raw instanceof Map<?, ?> rawMap)) {
                continue;
            }
            Map<String, Object> map = new LinkedHashMap<>();
            rawMap.forEach((k, v) -> map.put(String.valueOf(k), v));
            String type = String.valueOf(map.getOrDefault("type", ""));
            Object codeObj = map.get("index_code");
            if (codeObj == null) {
                codeObj = map.get("industry_code");
            }
            String code = String.valueOf(codeObj == null ? "" : codeObj);
            if (!type.isBlank() && !"null".equals(code) && !code.isBlank()) {
                parts.add(type + "-" + code);
            }
        }
        return parts.isEmpty() ? "mixed" : String.join("-", parts);
    }
}
