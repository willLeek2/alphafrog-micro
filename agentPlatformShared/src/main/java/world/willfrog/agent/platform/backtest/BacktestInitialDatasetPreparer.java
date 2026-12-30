package world.willfrog.agent.platform.backtest;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.storage.AgentStoragePaths;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 规则分仓回测的第一号只读数据集：把创建请求里的期初状态写成
 * {@code 00_backtest_initial_state.json}，锁到运行级数据集编号 1，并把规范化内容写入
 * {@code AgentRun.ext.backtest_initial_dataset}。
 *
 * <p>磁盘文件若因 7 天保留期被清掉，会按扩展字段里保存的原文原地重写，再调用已有的
 * {@link AgentRunDatasetRegistry#restore}。不修改登记表源码。</p>
 */
@Component
@Slf4j
public class BacktestInitialDatasetPreparer {

    static final String FROM_TS_CODE = "UNCERTAIN";
    private static final Set<String> PRICE_MODES = Set.of(
            "hl_avg", "open", "close", "next_open", "high", "low", "vwap");
    private static final TypeReference<LinkedHashMap<String, Object>> LINKED_MAP =
            new TypeReference<>() {
            };

    private final ObjectMapper objectMapper;
    private final AgentRunMapper runMapper;
    private final AgentRunDatasetRegistry datasetRegistry;
    private final AgentStoragePaths storagePaths;

    public BacktestInitialDatasetPreparer(ObjectMapper objectMapper,
                                          AgentRunMapper runMapper,
                                          AgentRunDatasetRegistry datasetRegistry,
                                          AgentStoragePaths storagePaths) {
        this.objectMapper = objectMapper.copy();
        this.objectMapper.enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
        this.runMapper = runMapper;
        this.datasetRegistry = datasetRegistry;
        this.storagePaths = storagePaths;
    }

    /**
     * 非回测场景直接返回。回测场景写出（或补写）第一号数据集文件并恢复登记。
     */
    public void ensurePrepared(AgentRun run) {
        if (run == null || run.getId() == null || run.getId().isBlank()) {
            return;
        }
        if (!BacktestSceneSupport.isPortfolioRuleBacktest(run.getExt(), objectMapper)) {
            return;
        }
        Map<String, Object> stored = readStoredMetadata(run);
        String content = storedContent(stored);
        if (content == null || content.isEmpty()) {
            Map<String, Object> normalized = normalizeInitialState(
                    BacktestSceneSupport.readContextMap(run.getExt(), objectMapper));
            content = writeJson(normalized);
            stored = persistMetadata(run, normalized, content, writeFiles(run.getId(), content));
        } else if (!bothInitialFilesExist(stored)) {
            writeFiles(run.getId(), content);
        }
        restoreDatasetOne(run.getId(), stored, content);
    }

    Map<String, Object> normalizeInitialState(Map<String, Object> context) {
        Map<String, Object> source = context == null ? Map.of() : context;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", BacktestSceneSupport.SCHEMA_VERSION);
        body.put("portfolioId", toPortfolioId(source.get("portfolioId")));
        body.put("startDate", stringValue(source.get("startDate")));
        body.put("endDate", stringValue(source.get("endDate")));
        body.put("priceMode", normalizePriceMode(source.get("priceMode")));
        body.put("commissionRate", toCommissionRate(source.get("commissionRate")));
        body.put("cash", moneyString(source.get("cash")));
        body.put("listedPositions", normalizeListed(source.get("listedPositions")));
        body.put("otcPositions", normalizeOtc(source.get("otcPositions")));
        body.put("cashFlows", normalizeCashFlows(source.get("cashFlows")));
        return body;
    }

    private Map<String, Object> persistMetadata(AgentRun run,
                                                Map<String, Object> normalized,
                                                String content,
                                                Path dataFile) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("normalized", normalized);
        metadata.put("content", content);
        metadata.put("sha256", sha256Hex(content.getBytes(StandardCharsets.UTF_8)));
        metadata.put("persistedPath", dataFile.toAbsolutePath().toString());
        metadata.put("sortKey", BacktestSceneSupport.INITIAL_STATE_FILE);
        metadata.put("originalId", BacktestSceneSupport.INITIAL_STATE_ORIGINAL_ID);
        metadata.put("fromTsCode", FROM_TS_CODE);
        metadata.put("format", BacktestSceneSupport.DATASET_FORMAT);
        metadata.put("bytes", (long) content.getBytes(StandardCharsets.UTF_8).length);

        Map<String, Object> ext = readExtMap(run.getExt());
        ext.put(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY, metadata);
        String extJson = writeJson(ext);
        if (runMapper != null && run.getUserId() != null && !run.getUserId().isBlank()) {
            runMapper.updateExt(run.getId(), run.getUserId(), extJson);
        }
        run.setExt(extJson);
        return metadata;
    }

    private Path writeFiles(String runId, String content) {
        Path dir = storagePaths.requireWritableRoot(storagePaths.datasetRoot(), AgentStoragePaths.KEY_DATASET_ROOT)
                .resolve("backtest_initial")
                .resolve(runId);
        try {
            Files.createDirectories(dir);
            Path dataFile = dir.resolve(BacktestSceneSupport.INITIAL_STATE_FILE);
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            Files.write(dataFile, bytes);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("datasetId", BacktestSceneSupport.INITIAL_STATE_ORIGINAL_ID);
            meta.put("format", BacktestSceneSupport.DATASET_FORMAT);
            meta.put("dataFileName", BacktestSceneSupport.INITIAL_STATE_FILE);
            meta.put("bytes", (long) bytes.length);
            meta.put("rowCount", 1);
            meta.put("columns", List.of(
                    "schemaVersion", "portfolioId", "startDate", "endDate", "priceMode",
                    "commissionRate", "cash", "listedPositions", "otcPositions", "cashFlows"));
            meta.put("metadataStatus", "complete");
            Files.writeString(dir.resolve(BacktestSceneSupport.INITIAL_STATE_META_FILE),
                    writeJson(meta), StandardCharsets.UTF_8);
            return dataFile.toAbsolutePath().normalize();
        } catch (Exception failure) {
            throw new IllegalStateException("写出回测第一号数据集失败: runId=" + runId, failure);
        }
    }

    private void restoreDatasetOne(String runId, Map<String, Object> stored, String content) {
        if (datasetRegistry == null) {
            return;
        }
        String persistedPath = stringValue(stored.get("persistedPath"));
        if (persistedPath.isBlank()) {
            persistedPath = writeFiles(runId, content).toString();
        }
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(
                1,
                BacktestSceneSupport.INITIAL_STATE_ORIGINAL_ID,
                persistedPath,
                FROM_TS_CODE,
                BacktestSceneSupport.INITIAL_STATE_FILE);
        datasetRegistry.restore(runId, new AgentRunDatasetSnapshot(List.of(entry), List.of()));
    }

    private Map<String, Object> readStoredMetadata(AgentRun run) {
        JsonNode ext = BacktestSceneSupport.parseObject(run.getExt(), objectMapper);
        if (ext == null) {
            return Map.of();
        }
        JsonNode stored = ext.get(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY);
        if (stored == null || stored.isNull() || !stored.isObject()) {
            return Map.of();
        }
        Map<String, Object> map = objectMapper.convertValue(stored, LINKED_MAP);
        return map == null ? Map.of() : map;
    }

    private String storedContent(Map<String, Object> stored) {
        Object raw = stored.get("content");
        if (raw instanceof String text && !text.isEmpty()) {
            return text;
        }
        if (raw != null && !(raw instanceof String)) {
            String content = String.valueOf(raw);
            if (!content.isEmpty()) {
                return content;
            }
        }
        Object normalized = stored.get("normalized");
        if (normalized instanceof Map<?, ?>) {
            return writeJson(normalized);
        }
        return "";
    }

    private static boolean bothInitialFilesExist(Map<String, Object> stored) {
        String persistedPath = stringValue(stored.get("persistedPath"));
        if (persistedPath.isBlank()) {
            return false;
        }
        Path dataFile = Path.of(persistedPath);
        Path metaFile = dataFile.getParent() == null
                ? null
                : dataFile.getParent().resolve(BacktestSceneSupport.INITIAL_STATE_META_FILE);
        return Files.isRegularFile(dataFile) && metaFile != null && Files.isRegularFile(metaFile);
    }

    private Map<String, Object> readExtMap(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> map = objectMapper.readValue(extJson, LINKED_MAP);
            return map == null ? new LinkedHashMap<>() : map;
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
    }

    private List<Map<String, Object>> normalizeListed(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : asList(raw)) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tsCode", stringValue(map.get("tsCode")));
            row.put("qty", toInteger(map.get("qty")));
            result.add(row);
        }
        return result;
    }

    private List<Map<String, Object>> normalizeOtc(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : asList(raw)) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tsCode", stringValue(map.get("tsCode")));
            row.put("qty", moneyString(map.get("qty")));
            result.add(row);
        }
        return result;
    }

    private List<Map<String, Object>> normalizeCashFlows(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : asList(raw)) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", stringValue(map.get("date")));
            row.put("amount", moneyString(map.get("amount")));
            if (map.get("note") != null) {
                row.put("note", stringValue(map.get("note")));
            }
            result.add(row);
        }
        return result;
    }

    private static List<?> asList(Object raw) {
        if (raw instanceof List<?> list) {
            return list;
        }
        return List.of();
    }

    private static String normalizePriceMode(Object raw) {
        String mode = stringValue(raw);
        return PRICE_MODES.contains(mode) ? mode : BacktestSceneSupport.DEFAULT_PRICE_MODE;
    }

    private static Object toPortfolioId(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        String text = stringValue(raw);
        if (text.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static BigDecimal toCommissionRate(Object raw) {
        if (raw == null) {
            return BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
        }
        try {
            return new BigDecimal(String.valueOf(raw)).setScale(6, RoundingMode.HALF_UP);
        } catch (NumberFormatException ignored) {
            return BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
        }
    }

    private static int toInteger(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        String text = stringValue(raw);
        if (text.isBlank()) {
            return 0;
        }
        try {
            return new BigDecimal(text).intValue();
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static String moneyString(Object raw) {
        if (raw == null) {
            return "0.00";
        }
        try {
            return new BigDecimal(String.valueOf(raw)).setScale(2, RoundingMode.HALF_UP).toPlainString();
        } catch (NumberFormatException ignored) {
            return "0.00";
        }
    }

    private static String stringValue(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception failure) {
            throw new IllegalStateException("序列化回测期初状态失败", failure);
        }
    }

    static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
