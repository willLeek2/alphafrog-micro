package world.willfrog.agent.tools.dataanalysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.context.ApplicationEventPublisher;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.tools.datafrog.DataFrogObjectClient;
import world.willfrog.agent.tools.datafrog.PlatformObjectContentCache;
import world.willfrog.agent.tools.datafrog.PlatformObjectRestoreException;
import world.willfrog.agent.tools.datafrog.PlatformObjectRunFiles;
import world.willfrog.agent.tools.dataset.DatasetEntryMetadataReader;
import world.willfrog.agent.tools.dataset.RunLevelIdResolver;
import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.DatasetPersistedEvent;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * LangChain4j 工具 queryDataset：普通用户对当前 Run 已授权数据集的表格统计。
 *
 * <p>执行体是服务进程内的内存分析引擎（DuckDB 嵌入连接）：每次查询建立独立内存连接，
 * 把授权数据集物化成内存临时表（表名 t&lt;编号&gt;），载入完成后单向关闭外部文件访问，
 * 再执行用户语句。保护共六层：连接级内存上限、守护线程到点取消（取消发生在结果返回给用户之前）、
 * 档位行数上限、同一用户同时仅一条查询、进程内并发查询总数上限、外部文件访问单向关闭
 * （用户语句读写本机文件被引擎拒绝，且该设置运行期不能重新放开）。</p>
 *
 * <p>同一用户同时仅一条查询只在本进程内生效，实现是本类的 {@code activeUserQueries}
 * （进程内会话占用标记）。多实例部署时，每个实例可以各自接受该用户的一条查询。
 * 本工具使用进程内标记，不接数据库咨询锁，也不做跨实例互斥。</p>
 */
@Component
@Slf4j
public class DatasetQueryTools {

    /** 产品档位的语句超时与返回行数上限（方案固定值，模型不能自定义）。 */
    record ProductTier(int statementTimeoutSeconds, int rowCap) {}

    static final Map<String, ProductTier> PRODUCT_TIERS = Map.of(
            "INTERACTIVE", new ProductTier(30, 100),
            "BACKGROUND", new ProductTier(120, 1000));

    /** 单次结果体积上限（与原沙箱运行器同值）：宽表即使行数达标也可能超限。 */
    static final int RESULT_SIZE_CAP_BYTES = 900 * 1024;

    private final ObjectMapper objectMapper;
    private final DatasetEntryMetadataReader metadataReader;

    @Autowired(required = false)
    private AgentRunDatasetRegistry agentRunDatasetRegistry;

    @Autowired(required = false)
    private DataFrogObjectClient dataFrogObjectClient;

    @Autowired(required = false)
    private PlatformObjectContentCache platformObjectContentCache;

    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;

    @Autowired(required = false)
    private ProducerPromptTexts promptTexts;

    /** 进程内并发查询总数上限（运行时配置默认值）。 */
    @Value("${agent.tool.dataset-query.max-concurrent:4}")
    private int maxConcurrentQueries = 4;

    /** 单连接内存上限，单位 MiB（运行时配置默认值；进程峰值约为上限的 3 倍，预算按此留）。 */
    @Value("${agent.tool.dataset-query.memory-limit-mb:256}")
    private int memoryLimitMb = 256;

    /** 引擎线程数：查询受语句超时与内存上限约束，线程不是产品档位维度。 */
    @Value("${agent.tool.dataset-query.threads:2}")
    private int engineThreads = 2;

    /**
     * 单测覆盖档位超时秒数；0 表示使用档位默认值。生产保持 0。
     */
    private int statementTimeoutOverrideSeconds = 0;

    /** 进程内并发查询总数闸门；容量取自运行时配置，装配时初始化。 */
    private volatile Semaphore querySlots = new Semaphore(4);

    /** 同一用户同时仅一条查询：进程内的会话占用标记。 */
    private final Set<String> activeUserQueries = ConcurrentHashMap.newKeySet();

    /** 守护线程池：语句超时到点取消，取消发生在结果返回之前。 */
    private final ScheduledExecutorService cancelWatchdog =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "dataset-query-cancel-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    public DatasetQueryTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.metadataReader = new DatasetEntryMetadataReader(objectMapper);
    }

    /** 配置注入完成后初始化并发闸门容量。 */
    @jakarta.annotation.PostConstruct
    void initQuerySlots() {
        querySlots = new Semaphore(Math.max(1, maxConcurrentQueries));
    }

    /** 单测重设进程内并发查询总数上限并重建闸门。生产路径走装配后的 {@link #initQuerySlots()}。 */
    void configureMaxConcurrentQueries(int maxConcurrent) {
        this.maxConcurrentQueries = Math.max(1, maxConcurrent);
        initQuerySlots();
    }

    /** 写给模型的完整说明只维护在 classpath 权威文件里，目录构建时覆盖成权威正文。 */
    public static String loadToolDescription() {
        return world.willfrog.agent.platform.service.ToolDescriptionTexts.require("queryDataset");
    }

    /**
     * LangChain4j 暴露给模型的入口：SQL 文本、数据集标识、产品档位。
     * {@code dataset_ids} 接受运行内整数编号、本轮已登记的原始 {@code dataset_id}，
     * 以及尚未挂载的 {@code ds_} 平台对象标识。方法名即工具名；说明正文在目录构建时覆盖成权威文件。
     */
    @Tool
    public String queryDataset(String sql, String dataset_ids, String product_tier) {
        return queryDatasetPrompt(sql, dataset_ids, product_tier).text();
    }

    public PromptText queryDatasetPrompt(String sql, String datasetIds, String productTier) {
        return execute(sql, datasetIds, productTier);
    }

    private PromptText execute(String sql, String datasetIds, String productTier) {
        long toolStartMs = System.currentTimeMillis();
        List<Path> pinnedCachePaths = new ArrayList<>();
        try {
            return executeWithPinnedCache(sql, datasetIds, productTier, toolStartMs, pinnedCachePaths);
        } finally {
            if (platformObjectContentCache != null) {
                for (Path pinned : pinnedCachePaths) {
                    platformObjectContentCache.endSandboxCopy(pinned);
                }
            }
        }
    }

    private PromptText executeWithPinnedCache(String sql, String datasetIds, String productTier,
                                              long toolStartMs, List<Path> pinnedCachePaths) {
        String tier = productTier == null || productTier.isBlank()
                ? "INTERACTIVE"
                : productTier.trim().toUpperCase(Locale.ROOT);
        ProductTier tierLimits = PRODUCT_TIERS.get(tier);
        if (tierLimits == null) {
            return fail("UNKNOWN_TIER", policy("sqlUnknownTierAdvice"),
                    Map.of("legal_tiers", List.of("INTERACTIVE", "BACKGROUND"), "retryable", true));
        }
        if (sql == null || sql.isBlank()) {
            return fail("MISSING_SQL", "sql is required", Map.of("retryable", true));
        }
        String runId = AgentContext.getRunId();
        AgentRunDatasetRegistry registry = this.agentRunDatasetRegistry;
        if (runId == null || runId.isBlank() || registry == null) {
            return fail("RUN_LEVEL_IDS_UNAVAILABLE",
                    "Run-level dataset ids require an active run and AgentRunDatasetRegistry",
                    Map.of("run_id", runId == null ? "" : runId));
        }
        String[] parsedDatasetNumbers = RunLevelIdResolver.parseIds(datasetIds);
        if (parsedDatasetNumbers.length == 0) {
            return fail("MISSING_IDS", "dataset_ids is empty; at least one is required",
                    Map.of("retryable", true));
        }
        RunLevelIdResolver.FlexibleIdResolution flexible = RunLevelIdResolver.resolveFlexibleIds(
                parsedDatasetNumbers, registry, runId, "dataset", false);
        List<AgentRunDatasetEntry> resolvedDatasets = new ArrayList<>(flexible.resolved());
        List<Map<String, Object>> illegalRefs = new ArrayList<>(flexible.illegal());
        if (!illegalRefs.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("illegal_dataset_refs", illegalRefs);
            details.put("legal_dataset_numbers", registry.listDatasetNumbers(runId));
            details.put("retryable", true);
            return fail("ILLEGAL_RUN_LEVEL_IDS", policy("sqlIllegalRunIdsAdvice"), details);
        }

        String userId = currentUserId();
        if (!activeUserQueries.add(userId)) {
            return fail("SESSION_QUERY_IN_PROGRESS",
                    "another dataset query is already running for this user; "
                            + "wait for it to finish or retry shortly",
                    Map.of("retryable", true));
        }
        if (!querySlots.tryAcquire()) {
            activeUserQueries.remove(userId);
            return fail("QUERY_SLOTS_BUSY",
                    "本地查询并发已满，请稍后重试",
                    Map.of("retryable", true, "max_concurrent", maxConcurrentQueries));
        }
        try {
            if (!flexible.unmountedPlatformObjectIds().isEmpty()) {
                try {
                    resolvedDatasets.addAll(mountUnmountedPlatformObjects(
                            runId, flexible.unmountedPlatformObjectIds(), pinnedCachePaths));
                } catch (IllegalStateException mountFailure) {
                    return fail("PLATFORM_OBJECT_UNAVAILABLE",
                            mountFailure.getMessage(),
                            Map.of("retryable", true,
                                    "platform_object_ids", flexible.unmountedPlatformObjectIds()));
                }
            }
            PlatformObjectRunFiles.ensurePresent(platformObjectContentCache, resolvedDatasets, pinnedCachePaths);
            QueryOutcome outcome = runQuery(sql, resolvedDatasets, tierLimits);
            log.debug("dataset query finished in {} ms", System.currentTimeMillis() - toolStartMs);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("product_tier", tier);
            body.put("columns", outcome.columns());
            body.put("rows", outcome.rows());
            body.put("row_count", outcome.rows().size());
            body.put("row_cap", tierLimits.rowCap());
            body.put("truncated", outcome.truncated());
            return PromptText.runtimeData(objectMapper.writeValueAsString(body));
        } catch (QueryTimeoutException timeout) {
            return fail("STATEMENT_TIMEOUT",
                    "语句超过本档位时限，没有返回部分结果",
                    Map.of("retryable", true,
                            "statement_timeout_seconds", statementTimeoutSeconds(tierLimits)));
        } catch (QueryResultTooLargeException tooLarge) {
            return fail("QUERY_RESULT_TOO_LARGE",
                    "结果体积超过单次返回上限，请收窄查询（减少列或行）后重试",
                    Map.of("retryable", true, "result_size_cap_bytes", RESULT_SIZE_CAP_BYTES));
        } catch (UnsupportedDatasetFormatException unsupported) {
            return fail("UNSUPPORTED_DATASET_FORMAT", unsupported.getMessage(),
                    Map.of("retryable", false));
        } catch (PlatformObjectRestoreException restoreFailure) {
            Map<String, Object> details = new LinkedHashMap<>(restoreFailure.details());
            details.put("retryable", true);
            return fail(restoreFailure.errorCode(), restoreFailure.getMessage(), details);
        } catch (SQLException sqlFailure) {
            String message = sqlFailure.getMessage() == null ? "查询执行失败" : sqlFailure.getMessage();
            return fail("SQL_FAILED", message, Map.of("retryable", true));
        } catch (Exception failure) {
            log.error("Dataset query tool error", failure);
            return fail("TOOL_ERROR", "本地查询执行错误",
                    Map.of("message", failure.getMessage() == null ? "" : failure.getMessage()));
        } finally {
            querySlots.release();
            activeUserQueries.remove(userId);
        }
    }

    private List<AgentRunDatasetEntry> mountUnmountedPlatformObjects(
            String runId, List<String> platformObjectIds, List<Path> pinnedCachePaths) {
        if (dataFrogObjectClient == null || eventPublisher == null || platformObjectContentCache == null
                || agentRunDatasetRegistry == null) {
            throw new IllegalStateException(
                    "Platform object channel is not wired; ds_ ids cannot be mounted in this deployment");
        }
        List<AgentRunDatasetEntry> mounted = new ArrayList<>(platformObjectIds.size());
        for (String objectId : platformObjectIds) {
            world.willfrog.datafrog.idl.DataObjectCard card = dataFrogObjectClient.getDataObject(objectId);
            Path csvPath = platformObjectContentCache.resolve(
                    objectId, card.getCurrentVersion(), card.getContentChecksum());
            pinnedCachePaths.add(csvPath);
            eventPublisher.publishEvent(new DatasetPersistedEvent(
                    this, runId, objectId, csvPath.toString(), null, csvPath.getFileName().toString(),
                    DatasetPersistedEvent.SOURCE_PLATFORM_OBJECT));
            AgentRunDatasetEntry entry = agentRunDatasetRegistry.snapshot(runId).datasets().stream()
                    .filter(e -> objectId.equals(e.originalId()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "Platform object CSV was not registered into the run registry: " + objectId));
            mounted.add(entry);
        }
        return mounted;
    }

    /** 单条查询的产物：列、行与是否因行数上限被截断。 */
    private record QueryOutcome(List<String> columns, List<List<Object>> rows, boolean truncated) {}

    private static final class QueryTimeoutException extends RuntimeException {}

    private static final class QueryResultTooLargeException extends RuntimeException {}

    private static final class UnsupportedDatasetFormatException extends RuntimeException {
        UnsupportedDatasetFormatException(String message) {
            super(message);
        }
    }

    /** 建内存连接、挂视图、执行并按行数与体积收口。 */
    private QueryOutcome runQuery(String sql, List<AgentRunDatasetEntry> datasets,
                                  ProductTier tierLimits) throws Exception {
        try (Connection connection = openBoundedConnection()) {
            mountDatasets(connection, datasets);
            try (Statement statement = connection.createStatement()) {
                // 超时只用守护线程到点取消：驱动的 setQueryTimeout 会遗留非守护线程，
                // 影响服务进程的优雅停机；Statement.cancel() 实测同样能真正中断查询。
                ScheduledFuture<?> canceller = scheduleCancel(statement,
                        statementTimeoutSeconds(tierLimits));
                try {
                    try (ResultSet resultSet = statement.executeQuery(sql)) {
                        return readOutcome(resultSet, tierLimits.rowCap());
                    }
                } catch (SQLException failure) {
                    if (isCancelOrTimeout(failure)) {
                        throw new QueryTimeoutException();
                    }
                    throw failure;
                } finally {
                    canceller.cancel(false);
                }
            }
        }
    }

    /**
     * 建立带边界的内存连接：内存上限与线程数在连接配置里给出。
     * 外部文件访问不在这里关：数据集文件要靠它载入，载入完成后由
     * {@link #mountDatasets} 单向关闭（见那里的说明）。
     */
    private Connection openBoundedConnection() throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("memory_limit", memoryLimitMb + "MB");
        properties.setProperty("threads", String.valueOf(engineThreads));
        return DriverManager.getConnection("jdbc:duckdb:", properties);
    }

    /**
     * 每个数据集物化成一张内存临时表（t1、t2……），全部载入后立即单向关闭外部文件访问。
     *
     * <p>不能用视图：视图是延迟读取，关闭外部文件访问之后再查视图会因读不到源文件而失败。
     * 顺序必须是「先 CREATE TEMP TABLE 物化载入，再 SET enable_external_access=false，
     * 最后执行用户语句」：实测该设置运行期只能收紧、不能重新放开，因此载入完成后关闭，
     * 用户语句读写本机文件（read_csv、ATTACH、COPY TO 等）被引擎拒绝且无法解锁。</p>
     */
    private void mountDatasets(Connection connection, List<AgentRunDatasetEntry> datasets) throws SQLException {
        for (AgentRunDatasetEntry dataset : datasets) {
            String alias = "t" + dataset.number();
            DatasetEntryMetadataReader.EntryMetadata metadata = metadataReader.read(dataset);
            String path = dataset.persistedPath().replace("'", "''");
            String format = metadata.format() == null ? "" : metadata.format().toLowerCase(Locale.ROOT);
            String source;
            switch (format) {
                case "parquet" -> source = "read_parquet('" + path + "')";
                case "csv", "" -> source = "read_csv('" + path + "', header=true, auto_detect=true)";
                case "json" -> source = jsonSource(path, metadata.recordsPath());
                default -> throw new UnsupportedDatasetFormatException(
                        "unsupported dataset format: " + format);
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TEMP TABLE " + alias + " AS SELECT * FROM " + source);
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET enable_external_access = false");
        }
    }

    /**
     * 表格 JSON 的视图来源：声明 recordsPath 时取该顶层对象数组，未声明时根数组即多行。
     * 嵌套列表与字典保留为 DuckDB 列表与结构列，不自动展开。
     */
    private static String jsonSource(String escapedPath, String recordsPath) {
        String read = "read_json('" + escapedPath + "', auto_detect=true)";
        if (recordsPath == null || recordsPath.isBlank()) {
            return read;
        }
        // 挂载语句是 CREATE TEMP TABLE ... AS SELECT * FROM <source>，
        // source 必须是表表达式；声明 recordsPath 时把该顶层数组列展开成多行。
        String field = recordsPath.replace("'", "''").replace("\"", "\"\"");
        return "(SELECT rec.* FROM (SELECT unnest(\"" + field + "\") AS rec FROM " + read + "))";
    }

    /** 实际使用的语句超时秒数：单测覆盖大于 0 时用覆盖值，否则用档位默认值。 */
    private int statementTimeoutSeconds(ProductTier tierLimits) {
        return statementTimeoutOverrideSeconds > 0
                ? statementTimeoutOverrideSeconds
                : tierLimits.statementTimeoutSeconds();
    }

    /** 守护线程到点取消：超时即中断查询，取消发生在结果返回给用户之前。 */
    private ScheduledFuture<?> scheduleCancel(Statement statement, int timeoutSeconds) {
        return cancelWatchdog.schedule(() -> {
            try {
                statement.cancel();
            } catch (SQLException ignored) {
                // 连接已关闭时取消动作无意义。
            }
        }, timeoutSeconds, TimeUnit.SECONDS);
    }

    private static boolean isCancelOrTimeout(SQLException failure) {
        String message = failure.getMessage() == null ? "" : failure.getMessage().toLowerCase(Locale.ROOT);
        return message.contains("interrupt")
                || message.contains("cancel")
                || message.contains("timeout");
    }

    /** 读取循环按档位封顶行数，并核算结果体积。 */
    private QueryOutcome readOutcome(ResultSet resultSet, int rowCap) throws Exception {
        ResultSetMetaData metaData = resultSet.getMetaData();
        int columnCount = metaData.getColumnCount();
        List<String> columns = new ArrayList<>();
        for (int index = 1; index <= columnCount; index++) {
            columns.add(metaData.getColumnLabel(index));
        }
        List<List<Object>> rows = new ArrayList<>();
        int estimatedBytes = 0;
        while (resultSet.next() && rows.size() < rowCap) {
            List<Object> row = new ArrayList<>(columnCount);
            for (int index = 1; index <= columnCount; index++) {
                Object normalized = normalize(resultSet.getObject(index));
                row.add(normalized);
                estimatedBytes += normalized instanceof String text ? text.length() * 2 + 8 : 16;
            }
            rows.add(row);
            if (estimatedBytes > RESULT_SIZE_CAP_BYTES) {
                throw new QueryResultTooLargeException();
            }
        }
        boolean truncated = rows.size() == rowCap && resultSet.next();
        return new QueryOutcome(columns, rows, truncated);
    }

    /** DuckDB JDBC 返回值归一：日期时间转 ISO 字符串、小数转浮点、二进制转 base64。 */
    static Object normalize(Object value) {
        if (value instanceof java.math.BigDecimal decimal) {
            return decimal.doubleValue();
        }
        if (value instanceof byte[] binary) {
            return Base64.getEncoder().encodeToString(binary);
        }
        if (value instanceof Temporal temporal) {
            return temporal.toString();
        }
        return value;
    }

    private static String currentUserId() {
        String userId = AgentContext.getUserId();
        return userId == null || userId.isBlank() ? "anonymous" : userId;
    }

    private PromptText fail(String code, Object message, Map<String, Object> details) {
        return ProducerPromptTexts.failure(objectMapper, "queryDataset", code, message, details, Map.of(), null);
    }

    private PromptText policy(String fragment) {
        if (promptTexts == null) throw new world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException(
                world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked.PROMPT_SOURCE_MISSING, "producer-policy");
        return promptTexts.policy(fragment);
    }
}
