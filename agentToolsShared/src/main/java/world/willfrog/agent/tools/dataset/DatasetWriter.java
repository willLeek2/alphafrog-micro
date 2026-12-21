package world.willfrog.agent.tools.dataset;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.storage.AgentStoragePaths;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
@Slf4j
public class DatasetWriter {

    // D04：dataset 根目录改经统一存储门面解析（新键 agent.storage.dataset-root →
    // 旧键别名 agent.tools.market-data.dataset.path → 默认 /data/agent_datasets），
    // 本类不再直接持有根键 @Value
    private final AgentStoragePaths storagePaths;

    @Value("${agent.tools.market-data.dataset.database-fetched-path:/data/database_fetched}")
    private String databaseFetchedPath;

    @Value("${agent.tools.market-data.dataset.enabled:true}")
    private boolean enabled;

    @Autowired(required = false)
    private AgentLlmLocalConfigLoader localConfigLoader;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public boolean isEnabled() {
        return resolveEnabled();
    }

    public String getDatasetPath() {
        return storagePaths.datasetRoot().toString();
    }

    public String getDatabaseFetchedPath() {
        return databaseFetchedPath;
    }

    public <T> String writeDataset(String type, String prefix, String tsCode, String start, String end,
                                   List<T> data,
                                   List<String> headers,
                                   Function<T, List<Object>> rowMapper) {
        if (!resolveEnabled()) {
            return null;
        }

        ensureDirectory();

        String uuid = UUID.randomUUID().toString().substring(0, 8);
        // datasetId format: <prefix>-<tsCode>-<start>-<end>-<uuid>
        // Sanitize components to ensure valid filename; hyphen stays so BRK-A.US is unchanged
        String safeTsCode = DatabaseFetchedPathStrategy.safeTsCode(tsCode);
        String datasetId = String.format("%s-%s-%s-%s-%s", prefix, safeTsCode, start, end, uuid);

        // New 4-layer path: database_fetched/<topic>/<tsCode>/<encodedString>/
        // type is the clean data type (e.g. "stock_daily") — NOT the runId-prefixed prefix
        // This ensures writer and registry compute the same path.
        String topic = DatabaseFetchedPathStrategy.resolveTopic(type);
        String encodedStr = DatabaseFetchedPathStrategy.encodedString(type, safeTsCode, start, end, headers);
        Path datasetDirPath = DatabaseFetchedPathStrategy.resolveDataPath(
                Path.of(databaseFetchedPath), topic, safeTsCode, encodedStr);
        File datasetDir = datasetDirPath.toFile();
        if (!datasetDir.exists()) {
            datasetDir.mkdirs();
        }

        // NO compat symlink — old flat-path symlink deleted in this version
        // (see task #39 V4: compat symlink was a source of broken dataset references)

        String csvFileName = safeTsCode + ".csv";
        File csvFile = new File(datasetDir, csvFileName);
        File metaFile = new File(datasetDir, safeTsCode + ".meta.json");

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(csvFile))) {
            // Write Header
            writer.write(String.join(",", headers));
            writer.newLine();

            // Write Data
            for (T item : data) {
                List<Object> row = rowMapper.apply(item);
                String line = row.stream()
                        .map(value -> value == null ? "" : csvEscape(String.valueOf(value)))
                        .collect(Collectors.joining(","));
                writer.write(line);
                writer.newLine();
            }
        } catch (IOException e) {
            log.error("Failed to write dataset CSV: " + datasetId, e);
            throw new RuntimeException("Failed to write dataset", e);
        }

        // Write Metadata
        try {
            DatasetSchemaHintResolver.SchemaHints hints = DatasetSchemaHintResolver.resolve(headers);
            DatasetMetadata meta = DatasetMetadata.builder()
                    .datasetId(datasetId)
                    .tsCode(tsCode)
                    .startDate(start)
                    .endDate(end)
                    .rowCount(data.size())
                    .bytes(Files.size(csvFile.toPath()))
                    .columns(headers)
                    .recommendedUsecols(hints.recommendedUsecols())
                    .recommendedDtype(hints.recommendedDtype())
                    .readProfiles(hints.readProfiles())
                    .metadataStatus("complete")
                    .format("csv")
                    .build();
            objectMapper.writeValue(metaFile, meta);
        } catch (IOException e) {
             log.error("Failed to write dataset Meta: " + datasetId, e);
        }

        return datasetId;
    }

    /**
     * CSV 字段的条件引号包裹（RFC 4180）：字段含逗号/双引号/换行时用双引号包住、内部双引号加倍。
     *
     * <p>不含这些字符的字段输出与裸字符串逐字节相同，既有数据集与读取方不受影响。
     * 指标库扩充后估值/股本换手/财务指标分类等 JSONB 列以原始 JSON 字符串进数据集，
     * 其中天然含逗号与双引号，不包裹会把 CSV 列分隔破坏掉、读取端整行错列。</p>
     */
    private static String csvEscape(String value) {
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0
                && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    private void ensureDirectory() {
        File dir = storagePaths.datasetRoot().toFile();
        if (!dir.exists()) {
            dir.mkdirs();
        }
    }

    private boolean resolveEnabled() {
        if (localConfigLoader == null) {
            return enabled;
        }
        return localConfigLoader.current()
                .map(AgentLlmProperties::getTools)
                .map(AgentLlmProperties.Tools::getMarketData)
                .map(AgentLlmProperties.MarketData::getDataset)
                .map(AgentLlmProperties.MarketDataDataset::getEnabled)
                .orElse(enabled);
    }

    @Data
    @Builder
    public static class DatasetMetadata {
        private String datasetId;
        private String tsCode;
        private String startDate;
        private String endDate;
        private int rowCount;
        private long bytes;
        private List<String> columns;
        private List<String> recommendedUsecols;
        private java.util.Map<String, String> recommendedDtype;
        private java.util.Map<String, List<String>> readProfiles;
        private String metadataStatus;
        private String format;
    }
}
