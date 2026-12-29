package world.willfrog.agent.tools.market.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.tools.dataset.DatasetManifest;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetSchemaHintResolver;
import world.willfrog.agent.tools.dataset.DatabaseFetchedPathStrategy;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.alphafrogmicro.common.datasource.MarketDbQuerySourceSelector;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 只读批量导出行情历史为 Parquet 分片。全部分片写盘成功后才登记；中途失败删除未登记文件，也不返回清单编号。
 */
@Component
@Slf4j
public class MarketHistoryExportTools {

    static final String TOOL = "exportMarketHistory";
    static final String DATASET_TYPE = "market_history_export";
    static final String SANDBOX_NOTE =
            "沙箱通过 /sandbox/paths_dataset.csv 的文件名对应本次运行编号，再用 load_datasets(编号) 读取。"
                    + "不要把平台 dataset_id 写进沙箱路径。";

    private final ObjectMapper objectMapper;
    private final DatasetRegistry datasetRegistry;
    private final ManifestWriter manifestWriter;
    private final MarketHistoryParquetWriter parquetWriter;

    @Autowired(required = false)
    private MarketDbQuerySourceSelector marketDbQuerySourceSelector;

    @Value("${agent.tools.market-data.dataset.database-fetched-path:/data/database_fetched}")
    private String databaseFetchedPath;

    public MarketHistoryExportTools(ObjectMapper objectMapper,
                                    DatasetRegistry datasetRegistry,
                                    ManifestWriter manifestWriter) {
        this(objectMapper, datasetRegistry, manifestWriter, new MarketHistoryParquetWriter());
    }

    MarketHistoryExportTools(ObjectMapper objectMapper,
                             DatasetRegistry datasetRegistry,
                             ManifestWriter manifestWriter,
                             MarketHistoryParquetWriter parquetWriter) {
        this.objectMapper = objectMapper;
        this.datasetRegistry = datasetRegistry;
        this.manifestWriter = manifestWriter;
        this.parquetWriter = parquetWriter;
    }

    @Tool
    public String exportMarketHistory(Integer startYear, Integer endYear, String kinds, Boolean includeDelisted) {
        int currentYear = Year.now(ZoneId.of("Asia/Shanghai")).getValue();
        if (startYear == null || endYear == null
                || startYear < 2017
                || endYear > currentYear
                || startYear > endYear
                || endYear - startYear + 1 > 10) {
            return fail("EXPORT_INVALID_RANGE",
                    "start_year/end_year 必须是整数年，下限 2017，跨度不超过 10 年，且不超过当年",
                    Map.of("start_year", startYear == null ? "" : startYear,
                            "end_year", endYear == null ? "" : endYear));
        }
        LocalDate start = LocalDate.of(startYear, 1, 1);
        LocalDate end = LocalDate.of(endYear, 12, 31);
        boolean keepDelisted = includeDelisted == null || includeDelisted;
        List<MarketHistoryExportKind> parsedKinds = parseKinds(kinds);
        if (kinds != null && !kinds.isBlank() && parsedKinds.isEmpty()) {
            return fail("EXPORT_KIND_UNKNOWN", "kinds 必须是已登记的行情导出类型，逗号分隔",
                    Map.of("kinds", nvl(kinds)));
        }
        if (parsedKinds.isEmpty()) {
            parsedKinds = List.of(MarketHistoryExportKind.values());
        }
        String startYmd = MarketHistoryExportPlanner.formatYmd(start);
        String endYmd = MarketHistoryExportPlanner.formatYmd(end);
        if (marketDbQuerySourceSelector == null || !marketDbQuerySourceSelector.available()) {
            return fail("EXPORT_DB_UNAVAILABLE", "行情只读库未启用或专用连接缺席", Map.of());
        }
        MarketDbQuerySourceSelector.ActiveSource source;
        try {
            source = marketDbQuerySourceSelector.activeSource();
        } catch (IllegalStateException wiring) {
            return fail("EXPORT_DB_UNAVAILABLE", wiring.getMessage(), Map.of());
        }

        List<Path> writtenFiles = new ArrayList<>();
        List<WrittenShard> shards = new ArrayList<>();
        try {
            for (MarketHistoryExportKind kind : parsedKinds) {
                Deque<MarketHistoryExportShard> pending = new ArrayDeque<>(
                        MarketHistoryExportPlanner.yearShards(kind, start, end));
                while (!pending.isEmpty()) {
                    MarketHistoryExportShard shard = pending.removeFirst();
                    String sql = MarketHistoryExportSql.selectSql(shard, keepDelisted);
                    long estimate;
                    try {
                        estimate = parquetWriter.estimateBytes(source.dataSource(), sql);
                    } catch (SQLException queryFailed) {
                        throw new ExportFailedException("EXPORT_QUERY_FAILED",
                                queryFailed.getMessage() == null ? "导出行情查询失败" : queryFailed.getMessage(),
                                Map.of("shard_key", shard.shardKey()));
                    }
                    if (estimate >= MarketHistoryExportPlanner.ESTIMATE_BUDGET_BYTES) {
                        List<MarketHistoryExportShard> finer = MarketHistoryExportPlanner.nextSplit(shard);
                        if (!finer.isEmpty()) {
                            for (int i = finer.size() - 1; i >= 0; i--) {
                                pending.addFirst(finer.get(i));
                            }
                            continue;
                        }
                        throw new ExportFailedException("EXPORT_OVER_BUDGET",
                                "写前估算达到 28 MiB 且无法继续切分",
                                Map.of("shard_key", shard.shardKey(), "estimated_bytes", estimate));
                    }
                    WrittenShard written = writeShard(source.dataSource(), shard, keepDelisted);
                    if (written.bytes() >= MarketHistoryExportPlanner.UPLOAD_SOFT_LIMIT_BYTES) {
                        List<MarketHistoryExportShard> finer = MarketHistoryExportPlanner.nextSplit(shard);
                        deleteQuietly(written.tmp());
                        if (!finer.isEmpty()) {
                            for (int i = finer.size() - 1; i >= 0; i--) {
                                pending.addFirst(finer.get(i));
                            }
                            continue;
                        }
                        if (written.bytes() >= MarketHistoryExportPlanner.HARD_LIMIT_BYTES) {
                            throw new ExportFailedException("EXPORT_OVER_HARD_LIMIT",
                                    "按月切分后分片仍达到 32 MiB 硬上限",
                                    Map.of("shard_key", shard.shardKey(), "bytes", written.bytes()));
                        }
                        throw new ExportFailedException("EXPORT_OVER_BUDGET",
                                "按月切分后分片仍达到 30 MiB",
                                Map.of("shard_key", shard.shardKey(), "bytes", written.bytes()));
                    }
                    promoteAndRecord(written, writtenFiles);
                    shards.add(written);
                }
            }
            List<String> datasetIds = registerAll(shards, startYmd, endYmd);
            String manifestId = registerManifest(shards, startYmd, endYmd, datasetIds);
            long totalRows = shards.stream().mapToLong(WrittenShard::rowCount).sum();
            long totalBytes = shards.stream().mapToLong(WrittenShard::bytes).sum();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("file_count", shards.size());
            data.put("total_rows", totalRows);
            data.put("total_bytes", totalBytes);
            data.put("dataset_ids", datasetIds);
            data.put("missing_days_summary", missingDaysSummary(source.dataSource(), startYmd, endYmd));
            if (!datasetIds.isEmpty()) {
                data.put("dataset_id", manifestId != null ? manifestId : datasetIds.get(0));
            }
            if (manifestId != null) {
                data.put("manifest_dataset_id", manifestId);
            }
            data.put("shards", shards.stream().map(WrittenShard::publicView).toList());
            data.put("sandbox_note", SANDBOX_NOTE);
            return ok(data);
        } catch (ExportFailedException failed) {
            writtenFiles.forEach(MarketHistoryExportTools::deleteQuietly);
            return fail(failed.code, failed.getMessage(), failed.details);
        } catch (Exception failure) {
            writtenFiles.forEach(MarketHistoryExportTools::deleteQuietly);
            return fail("EXPORT_WRITE_FAILED",
                    failure.getMessage() == null ? "导出行情历史失败" : failure.getMessage(),
                    Map.of());
        }
    }

    private WrittenShard writeShard(javax.sql.DataSource dataSource, MarketHistoryExportShard shard,
                                    boolean includeDelisted) {
        List<String> pathColumns = List.of(shard.kind().name());
        String safeKey = DatabaseFetchedPathStrategy.safeTsCode(shard.shardKey());
        Path dir = DatabaseFetchedPathStrategy.resolveDataPath(
                Path.of(databaseFetchedPath),
                DatabaseFetchedPathStrategy.resolveTopic(DATASET_TYPE),
                safeKey,
                DatabaseFetchedPathStrategy.encodedString(
                        DATASET_TYPE, safeKey, shard.startYmd(), shard.endYmd(), pathColumns));
        String fileName = safeKey + ".parquet";
        Path parquet = dir.resolve(fileName);
        Path tmp = MarketHistoryParquetWriter.tmpPath(parquet);
        Path meta = dir.resolve(safeKey + ".meta.json");
        try {
            Files.createDirectories(dir);
            MarketHistoryParquetWriter.WriteResult result =
                    parquetWriter.write(dataSource, MarketHistoryExportSql.selectSql(shard, includeDelisted), parquet);
            long bytes = Files.exists(tmp) ? Files.size(tmp) : 0L;
            String datasetId = datasetId(safeKey, shard.startYmd(), shard.endYmd());
            return new WrittenShard(shard, datasetId, fileName, parquet, tmp, meta, result.rowCount(),
                    bytes, result.columns(), pathColumns);
        } catch (ExportFailedException failed) {
            deleteQuietly(tmp);
            throw failed;
        } catch (SQLException queryFailed) {
            deleteQuietly(tmp);
            throw new ExportFailedException("EXPORT_QUERY_FAILED",
                    queryFailed.getMessage() == null ? "导出行情查询失败" : queryFailed.getMessage(),
                    Map.of("shard_key", shard.shardKey()));
        } catch (Exception failure) {
            deleteQuietly(tmp);
            deleteQuietly(parquet);
            deleteQuietly(meta);
            throw new ExportFailedException("EXPORT_WRITE_FAILED",
                    failure.getMessage() == null ? "写分片失败" : failure.getMessage(),
                    Map.of("shard_key", shard.shardKey()));
        }
    }

    private void promoteAndRecord(WrittenShard written, List<Path> writtenFiles) {
        try {
            MarketHistoryParquetWriter.promoteTmp(written.tmp(), written.parquet());
            DatasetSchemaHintResolver.SchemaHints hints = DatasetSchemaHintResolver.resolve(written.columns);
            Map<String, Object> metaBody = new LinkedHashMap<>();
            metaBody.put("datasetId", written.datasetId);
            metaBody.put("tsCode", written.shard.shardKey());
            metaBody.put("startDate", written.shard.startYmd());
            metaBody.put("endDate", written.shard.endYmd());
            metaBody.put("rowCount", written.rowCount);
            metaBody.put("bytes", written.bytes);
            metaBody.put("columns", written.columns);
            metaBody.put("recommendedUsecols", hints.recommendedUsecols());
            metaBody.put("recommendedDtype", hints.recommendedDtype());
            metaBody.put("readProfiles", hints.readProfiles());
            metaBody.put("metadataStatus", "complete");
            metaBody.put("format", "parquet");
            metaBody.put("recordsPath", written.fileName);
            objectMapper.writeValue(written.meta.toFile(), metaBody);
            writtenFiles.add(written.parquet());
            writtenFiles.add(written.meta);
        } catch (Exception failure) {
            deleteQuietly(written.tmp());
            deleteQuietly(written.parquet());
            deleteQuietly(written.meta);
            throw new ExportFailedException("EXPORT_WRITE_FAILED",
                    failure.getMessage() == null ? "校验后改名失败" : failure.getMessage(),
                    Map.of("shard_key", written.shard.shardKey()));
        }
    }

    private List<String> registerAll(List<WrittenShard> shards, String startDate, String endDate) {
        List<String> ids = new ArrayList<>();
        if (datasetRegistry == null || !datasetRegistry.isEnabled()) {
            return shards.stream().map(WrittenShard::datasetId).toList();
        }
        for (WrittenShard shard : shards) {
            datasetRegistry.registerDataset(
                    DATASET_TYPE, shard.shard.shardKey(), shard.shard.startYmd(), shard.shard.endYmd(),
                    shard.pathColumns, shard.datasetId, shard.rowCount, "parquet", shard.fileName);
            ids.add(shard.datasetId);
        }
        return ids;
    }

    private String registerManifest(List<WrittenShard> shards, String startDate, String endDate,
                                    List<String> datasetIds) {
        if (manifestWriter == null || !manifestWriter.isEnabled() || shards.isEmpty()) {
            return null;
        }
        List<DatasetManifest.ManifestMember> members = new ArrayList<>();
        int totalRows = 0;
        for (WrittenShard shard : shards) {
            totalRows += shard.rowCount;
            members.add(DatasetManifest.ManifestMember.builder()
                    .tsCode(shard.shard.shardKey())
                    .datasetId(shard.datasetId)
                    .status(DatasetManifest.ManifestMember.STATUS_READY)
                    .rowCount(shard.rowCount)
                    .bytes(shard.bytes)
                    .startDate(shard.shard.startYmd())
                    .endDate(shard.shard.endYmd())
                    .columns(shard.columns)
                    .build());
        }
        String manifestId = manifestWriter.writeManifest(
                DATASET_TYPE, compact(startDate), compact(endDate), members, totalRows, List.of("parquet"));
        if (manifestId != null && datasetRegistry != null && datasetRegistry.isEnabled()) {
            datasetRegistry.registerManifest(
                    DATASET_TYPE, compact(startDate), compact(endDate),
                    shards.stream().map(item -> item.shard.shardKey()).toList(),
                    List.of("parquet"), manifestId, shards.size(), shards.size(), 0, totalRows);
        }
        return manifestId;
    }

    private String datasetId(String shardKey, String start, String end) {
        String runId = AgentContext.getRunId();
        String prefix = (runId != null ? runId : "shared") + "-market_history_export";
        return prefix + "-" + shardKey + "-" + start + "-" + end + "-" + UUID.randomUUID();
    }

    private Map<String, Object> missingDaysSummary(javax.sql.DataSource dataSource, String startYmd, String endYmd) {
        Map<String, Object> summary = new LinkedHashMap<>();
        try {
            List<String> calendarDays = parquetWriter.queryYmdColumn(
                    dataSource, MarketHistoryExportSql.calendarOpenDaysSql(startYmd, endYmd));
            List<String> barDays = parquetWriter.queryYmdColumn(
                    dataSource, MarketHistoryExportSql.stockDailyDistinctDaysSql(startYmd, endYmd));
            java.util.LinkedHashSet<String> present = new java.util.LinkedHashSet<>(barDays);
            List<String> missing = new ArrayList<>();
            for (String day : calendarDays) {
                if (!present.contains(day)) {
                    missing.add(day);
                }
            }
            int sample = Math.min(missing.size(), 31);
            summary.put("computed", true);
            summary.put("calendar_open_days", calendarDays.size());
            summary.put("stock_daily_distinct_days", present.size());
            summary.put("missing_count", missing.size());
            summary.put("missing_days", missing.subList(0, sample));
            return summary;
        } catch (Exception failure) {
            summary.put("computed", false);
            summary.put("calendar_open_days", 0);
            summary.put("stock_daily_distinct_days", 0);
            summary.put("missing_count", 0);
            summary.put("missing_days", List.of());
            return summary;
        }
    }

    private static List<MarketHistoryExportKind> parseKinds(String kinds) {
        if (kinds == null || kinds.isBlank()) {
            return List.of();
        }
        List<MarketHistoryExportKind> parsed = new ArrayList<>();
        for (String part : kinds.split("[,|\\s]+")) {
            if (part.isBlank()) {
                continue;
            }
            MarketHistoryExportKind kind = MarketHistoryExportKind.parse(part);
            if (kind == null) {
                return List.of();
            }
            parsed.add(kind);
        }
        return parsed;
    }

    private static String compact(String raw) {
        return raw == null ? "" : raw.trim().replace("-", "");
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (Exception ignored) {
            // 失败清理尽力删除，不把次要异常抛给调用方
        }
    }

    private String ok(Map<String, Object> data) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("tool", TOOL);
        payload.put("data", data);
        payload.put("error", null);
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception failure) {
            return fail("EXPORT_WRITE_FAILED", "结果无法序列化", Map.of());
        }
    }

    private String fail(String code, String message, Map<String, Object> details) {
        return ProducerPromptTexts.failure(objectMapper, TOOL, code, message, details, Map.of(), null).text();
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private record WrittenShard(MarketHistoryExportShard shard, String datasetId, String fileName,
                                Path parquet, Path tmp, Path meta, int rowCount, long bytes,
                                List<String> columns, List<String> pathColumns) {
        Map<String, Object> publicView() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("kind", shard.kind().name());
            view.put("shard_key", shard.shardKey());
            view.put("start_date", shard.startYmd());
            view.put("end_date", shard.endYmd());
            view.put("bytes", bytes);
            view.put("row_count", rowCount);
            view.put("dataset_id", datasetId);
            view.put("file_name", fileName);
            return view;
        }
    }

    static final class ExportFailedException extends RuntimeException {
        private final String code;
        private final Map<String, Object> details;

        ExportFailedException(String code, String message, Map<String, Object> details) {
            super(message);
            this.code = code;
            this.details = details;
        }
    }
}
