package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import world.willfrog.agent.tools.dataset.RunLevelIdResolver;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;

/**
 * 统一业务数据入口的结果整形：把原工具返回的业务数据写成 CSV 或紧凑 JSON，
 * 处理 16 MiB 软上限、数据集落盘型结果读取、预览与返回信封。
 */
@Component
public class BusinessDataResultShaper {

    public static final String TOOL_NAME = "queryBusinessData";
    public static final int RESULT_MAX_BYTES = 16 * 1024 * 1024;
    public static final int MAX_PREVIEW_ROWS = 5;
    public static final int MAX_PREVIEW_STRING_CHARS = 200;
    public static final int MAX_PREVIEW_BYTES = 4000;
    public static final int MAX_PREVIEW_TEXT_CHARS = 2000;
    public static final int MAX_ENVELOPE_BYTES = 8192;
    public static final String TRUNCATION_SUFFIX = "…（已截断）";
    public static final String TABLE_TRUNCATION_NOTE =
            "结果超过 16 MiB 软上限，已写入前 %d 行（共 %d 行）；"
                    + "请缩小查询范围（如缩短日期区间、加过滤条件或分批查询）后用新的 fileName 再次调用，或处理现有文件。";

    private final ObjectMapper objectMapper;
    private final AgentRunDatasetRegistry datasetRegistry;

    public BusinessDataResultShaper(ObjectMapper objectMapper, AgentRunDatasetRegistry datasetRegistry) {
        this.objectMapper = objectMapper;
        this.datasetRegistry = datasetRegistry;
    }

    /** 整形请求：业务 data 节点、能力名、行数组键与是否表格结果。 */
    public record ShapeRequest(String capability, JsonNode data, String runId,
                               String rowArrayKey, boolean tableResult) {
    }

    /** 整形结果：成功时带文件字节与元数据，失败时带统一错误码。 */
    public record ShapeOutcome(
            boolean ok,
            String errorCode,
            String errorMessage,
            Map<String, Object> errorDetails,
            byte[] fileBytes,
            String format,
            List<String> columns,
            int rowCount,
            Integer totalRowCount,
            boolean truncated,
            boolean truncatedBySize,
            int sizeBytes,
            List<Map<String, Object>> previewRows,
            String previewText,
            String note,
            String datasetId,
            Integer datasetNumber,
            Integer rowCap,
            boolean truncatedBySource
    ) {
        public static ShapeOutcome error(String code, String message, Map<String, Object> details) {
            return new ShapeOutcome(false, code, message, details == null ? Map.of() : details,
                    null, null, List.of(), 0, null, false, false, 0,
                    null, null, null, null, null, null, false);
        }
    }

    /** 按能力元数据与业务 data 生成文件内容与预览。 */
    public ShapeOutcome shape(ShapeRequest request) {
        if (request == null) {
            return ShapeOutcome.error("INVALID_ARGUMENT", "结果整形请求为空", Map.of("retryable", false));
        }
        JsonNode data = request.data() == null || request.data().isMissingNode()
                ? NullNode.getInstance() : request.data();
        String datasetId = textOrNull(data, "dataset_id");
        if (request.tableResult() && data.isObject() && datasetId != null) {
            ShapeOutcome datasetOutcome = shapeDataset(request, data, datasetId);
            if (datasetOutcome != null) {
                return datasetOutcome;
            }
        }
        if (request.tableResult() && data.isObject()) {
            return shapeInlineTable(request, data);
        }
        return shapeJson(data);
    }

    // ------------------------------------------------------------------
    // 数据集落盘型结果
    // ------------------------------------------------------------------

    private ShapeOutcome shapeDataset(ShapeRequest request, JsonNode data, String datasetId) {
        AgentRunDatasetEntry entry = resolveDatasetEntry(request.runId(), datasetId);
        if (entry == null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", request.capability());
            details.put("dataset_id", datasetId);
            details.put("retryable", false);
            return ShapeOutcome.error("DATASET_RESOLVE_FAILED",
                    "无法在当前运行的数据集登记表中找到该数据集：" + datasetId, details);
        }
        int datasetNumber = entry.number();
        String persistedPath = entry.persistedPath();
        byte[] rawBytes;
        try {
            rawBytes = Files.readAllBytes(Paths.get(persistedPath));
        } catch (Exception readFailure) {
            return fallbackToPreview(request, data, datasetId, datasetNumber);
        }
        boolean jsonFile = persistedPath != null
                && persistedPath.toLowerCase(Locale.ROOT).endsWith(".json");
        if (jsonFile) {
            JsonNode results = null;
            try {
                JsonNode datasetNode = objectMapper.readTree(rawBytes);
                if (datasetNode != null) {
                    results = datasetNode.get("results");
                }
            } catch (Exception ignored) {
                results = null;
            }
            if (results != null && results.isArray()) {
                List<String> columns = preferredColumns(data);
                if (columns.isEmpty()) {
                    columns = deriveColumns(results);
                }
                List<Map<String, JsonNode>> mappedRows = mapRows(results, columns,
                        preferredColumns(data).isEmpty());
                return buildTableOutcome(request.capability(), mappedRows, columns, data,
                        datasetId, datasetNumber, sourceTotal(data), null);
            }
            return fallbackToPreview(request, data, datasetId, datasetNumber);
        }
        String text = new String(rawBytes, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        List<List<String>> records;
        try {
            records = parseCsv(text);
        } catch (Exception parseFailure) {
            return fallbackToPreview(request, data, datasetId, datasetNumber);
        }
        if (records.isEmpty()) {
            return fallbackToPreview(request, data, datasetId, datasetNumber);
        }
        List<String> header = records.get(0);
        List<List<String>> dataRows = new ArrayList<>(records.subList(1, records.size()));
        List<String> columns = preferredColumns(data);
        if (columns.isEmpty()) {
            columns = new ArrayList<>(header);
        }
        List<List<String>> cellsRows = new ArrayList<>(dataRows.size());
        for (List<String> rawRow : dataRows) {
            List<String> row = new ArrayList<>(columns.size());
            for (int i = 0; i < columns.size(); i++) {
                row.add(i < rawRow.size() ? rawRow.get(i) : "");
            }
            cellsRows.add(row);
        }
        return buildTableFromCells(request.capability(), cellsRows, columns, data,
                datasetId, datasetNumber, sourceTotal(data), null, null);
    }

    private AgentRunDatasetEntry resolveDatasetEntry(String runId, String datasetId) {
        if (datasetRegistry == null || runId == null || runId.isBlank() || datasetId == null) {
            return null;
        }
        try {
            RunLevelIdResolver.FlexibleIdResolution resolution = RunLevelIdResolver.resolveFlexibleIds(
                    RunLevelIdResolver.parseIds(datasetId), datasetRegistry, runId, "dataset", false);
            if (resolution.resolved().size() != 1
                    || !resolution.illegal().isEmpty()
                    || !resolution.unmountedPlatformObjectIds().isEmpty()) {
                return null;
            }
            AgentRunDatasetEntry entry = resolution.resolved().get(0);
            if (!entry.isDataset() || entry.isPlatformObject()) {
                return null;
            }
            return entry;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private ShapeOutcome fallbackToPreview(ShapeRequest request, JsonNode data,
                                           String datasetId, Integer datasetNumber) {
        JsonNode preview = data.get("preview_rows");
        if (preview == null || !preview.isArray()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", request.capability());
            details.put("dataset_id", datasetId);
            details.put("retryable", false);
            return ShapeOutcome.error("DATASET_RESOLVE_FAILED",
                    "无法读取运行数据集文件：" + datasetId, details);
        }
        List<JsonNode> limited = new ArrayList<>();
        int limit = Math.min(MAX_PREVIEW_ROWS, preview.size());
        for (int i = 0; i < limit; i++) {
            limited.add(preview.get(i));
        }
        ArrayNode previewArray = objectMapper.createArrayNode();
        limited.forEach(previewArray::add);
        List<String> preferred = preferredColumns(data);
        List<String> columns = preferred.isEmpty() ? deriveColumns(previewArray) : preferred;
        List<Map<String, JsonNode>> mappedRows = mapRows(previewArray, columns, preferred.isEmpty());
        Integer total = sourceTotal(data);
        if (total == null) {
            total = preview.size();
        }
        return buildTableOutcome(request.capability(), mappedRows, columns, data,
                datasetId, datasetNumber, total, Boolean.TRUE);
    }

    // ------------------------------------------------------------------
    // 内联表格结果
    // ------------------------------------------------------------------

    private ShapeOutcome shapeInlineTable(ShapeRequest request, JsonNode data) {
        JsonNode rowsNode = findRowsArray(data, request.rowArrayKey());
        List<String> preferred = preferredColumns(data);
        if (rowsNode == null) {
            if ((data.has("rows") && data.get("rows").isIntegralNumber())
                    || !preferred.isEmpty()
                    || (data.has("preview_rows") && data.get("preview_rows").isArray())) {
                rowsNode = objectMapper.createArrayNode();
            } else {
                return shapeJson(data);
            }
        }
        List<String> columns = preferred.isEmpty() ? deriveColumns(rowsNode) : preferred;
        List<Map<String, JsonNode>> mappedRows = mapRows(rowsNode, columns, preferred.isEmpty());
        Integer total = sourceTotal(data);
        if (total == null) {
            total = rowsNode.size();
        }
        String datasetId = textOrNull(data, "dataset_id");
        Integer datasetNumber = integral(data.get("agent_run_dataset_id"));
        return buildTableOutcome(request.capability(), mappedRows, columns, data,
                datasetId, datasetNumber, total, null);
    }

    private JsonNode findRowsArray(JsonNode data, String primaryKey) {
        List<String> candidates = new ArrayList<>();
        if (primaryKey != null && !primaryKey.isBlank()) {
            candidates.add(primaryKey);
        }
        for (String key : List.of("rows", "preview_rows", "items", "results")) {
            if (!candidates.contains(key)) {
                candidates.add(key);
            }
        }
        for (String key : candidates) {
            JsonNode node = data.get(key);
            if (node != null && node.isArray()) {
                return node;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 表格字节构造
    // ------------------------------------------------------------------

    private ShapeOutcome buildTableOutcome(String capability,
                                           List<Map<String, JsonNode>> mappedRows,
                                           List<String> columns,
                                           JsonNode data,
                                           String datasetId,
                                           Integer datasetNumber,
                                           Integer totalRowCount,
                                           Boolean truncatedSourceOverride) {
        List<List<String>> cellsRows = new ArrayList<>(mappedRows.size());
        for (Map<String, JsonNode> row : mappedRows) {
            List<String> cells = new ArrayList<>(columns.size());
            for (String column : columns) {
                cells.add(formatCell(row.get(column)));
            }
            cellsRows.add(cells);
        }
        List<Map<String, Object>> previewCandidates = new ArrayList<>();
        int candidateCount = Math.min(MAX_PREVIEW_ROWS, mappedRows.size());
        for (int i = 0; i < candidateCount; i++) {
            Map<String, JsonNode> row = mappedRows.get(i);
            Map<String, Object> preview = new LinkedHashMap<>();
            for (String column : columns) {
                preview.put(column, previewValue(row.get(column)));
            }
            previewCandidates.add(preview);
        }
        Integer resolvedTotal = totalRowCount != null ? totalRowCount : mappedRows.size();
        boolean truncatedSource = truncatedSourceOverride != null
                ? truncatedSourceOverride
                : resolveTruncatedBySource(data, mappedRows.size());
        return buildTableFromCells(capability, cellsRows, columns, data, datasetId, datasetNumber,
                resolvedTotal, truncatedSource, previewCandidates);
    }

    private ShapeOutcome buildTableFromCells(String capability,
                                             List<List<String>> cellsRows,
                                             List<String> columns,
                                             JsonNode data,
                                             String datasetId,
                                             Integer datasetNumber,
                                             Integer totalRowCount,
                                             Boolean truncatedSourceOverride,
                                             List<Map<String, Object>> typedPreviewCandidates) {
        List<Map<String, Object>> previewCandidates = typedPreviewCandidates;
        if (previewCandidates == null) {
            previewCandidates = new ArrayList<>();
            int candidateCount = Math.min(MAX_PREVIEW_ROWS, cellsRows.size());
            for (int i = 0; i < candidateCount; i++) {
                List<String> cells = cellsRows.get(i);
                Map<String, Object> preview = new LinkedHashMap<>();
                for (int c = 0; c < columns.size(); c++) {
                    String value = c < cells.size() ? cells.get(c) : "";
                    preview.put(columns.get(c), truncatePreviewString(value, MAX_PREVIEW_STRING_CHARS));
                }
                previewCandidates.add(preview);
            }
        }
        byte[] headerBytes = (csvLine(columns) + "\r\n").getBytes(StandardCharsets.UTF_8);
        if (headerBytes.length > RESULT_MAX_BYTES) {
            return tableTooLarge(headerBytes.length, capability, totalRowCount, cellsRows.size());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(headerBytes, 0, headerBytes.length);
        int written = 0;
        boolean truncatedBySize = false;
        for (List<String> cells : cellsRows) {
            byte[] rowBytes = (csvLine(cells) + "\r\n").getBytes(StandardCharsets.UTF_8);
            if (rowBytes.length > RESULT_MAX_BYTES) {
                return tableTooLarge(rowBytes.length, capability, totalRowCount, cellsRows.size());
            }
            if (out.size() + rowBytes.length > RESULT_MAX_BYTES) {
                truncatedBySize = true;
                break;
            }
            out.write(rowBytes, 0, rowBytes.length);
            written++;
        }
        byte[] bytes = out.toByteArray();
        int totalForResponse = totalRowCount != null ? totalRowCount : cellsRows.size();
        boolean truncatedSource = truncatedSourceOverride != null
                ? truncatedSourceOverride
                : resolveTruncatedBySource(data, cellsRows.size());
        List<Map<String, Object>> previewRows = new ArrayList<>();
        int previewCount = Math.min(Math.min(MAX_PREVIEW_ROWS, written), previewCandidates.size());
        for (int i = 0; i < previewCount; i++) {
            previewRows.add(new LinkedHashMap<>(previewCandidates.get(i)));
        }
        previewRows = fitPreviewRows(previewRows);
        String note = null;
        if (truncatedBySize) {
            note = String.format(Locale.ROOT, TABLE_TRUNCATION_NOTE, written, totalForResponse);
        }
        return new ShapeOutcome(true, null, null, Map.of(), bytes, "csv", List.copyOf(columns),
                written, totalForResponse, truncatedBySize, truncatedBySize, bytes.length,
                previewRows, null, note, blankToNull(datasetId), datasetNumber,
                integral(data.get("row_cap")), truncatedSource);
    }

    private ShapeOutcome tableTooLarge(int totalBytes, String capability,
                                       Integer totalRowCount, int rowCount) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("capability", capability);
        details.put("total_bytes", totalBytes);
        details.put("retryable", false);
        return ShapeOutcome.error("RESULT_TOO_LARGE",
                "结果超过 16 MiB 软上限，单行内容过大，无法写入工作区文件；请缩小查询范围后重试", details);
    }

    private String csvLine(List<String> cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(csvEscape(cells.get(i)));
        }
        return sb.toString();
    }

    private static String csvEscape(String value) {
        if (value == null) {
            return "";
        }
        boolean needQuote = value.indexOf(',') >= 0 || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
        if (!needQuote) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    // ------------------------------------------------------------------
    // 行与列的展开、格式化
    // ------------------------------------------------------------------

    private List<String> preferredColumns(JsonNode data) {
        for (String key : List.of("fields", "columns")) {
            JsonNode node = data.get(key);
            if (node != null && node.isArray() && !node.isEmpty()) {
                List<String> columns = new ArrayList<>();
                boolean valid = true;
                for (JsonNode item : node) {
                    if (item == null || !item.isTextual() || item.textValue().isBlank()) {
                        valid = false;
                        break;
                    }
                    columns.add(item.textValue());
                }
                if (valid && !columns.isEmpty()) {
                    return columns;
                }
            }
        }
        return List.of();
    }

    private List<String> deriveColumns(JsonNode rowsNode) {
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        if (rowsNode == null || !rowsNode.isArray()) {
            return List.of();
        }
        int maxArrayLength = 0;
        for (JsonNode row : rowsNode) {
            if (row == null || row.isNull()) {
                continue;
            }
            if (row.isObject()) {
                LinkedHashMap<String, JsonNode> flat = new LinkedHashMap<>();
                flattenRow(row, "", flat);
                columns.addAll(flat.keySet());
            } else if (row.isArray()) {
                maxArrayLength = Math.max(maxArrayLength, row.size());
            } else {
                columns.add("value");
            }
        }
        if (columns.isEmpty() && maxArrayLength > 0) {
            for (int i = 1; i <= maxArrayLength; i++) {
                columns.add("column_" + i);
            }
        }
        return new ArrayList<>(columns);
    }

    private List<Map<String, JsonNode>> mapRows(JsonNode rowsNode, List<String> columns,
                                                boolean flattenObjects) {
        List<Map<String, JsonNode>> mapped = new ArrayList<>();
        if (rowsNode == null || !rowsNode.isArray()) {
            return mapped;
        }
        for (JsonNode row : rowsNode) {
            Map<String, JsonNode> rowMap = new LinkedHashMap<>();
            if (row == null || row.isNull()) {
                for (String column : columns) {
                    rowMap.put(column, NullNode.getInstance());
                }
            } else if (row.isArray()) {
                for (int i = 0; i < columns.size(); i++) {
                    rowMap.put(columns.get(i), i < row.size() ? row.get(i) : NullNode.getInstance());
                }
            } else if (row.isObject()) {
                if (flattenObjects) {
                    LinkedHashMap<String, JsonNode> flat = new LinkedHashMap<>();
                    flattenRow(row, "", flat);
                    for (String column : columns) {
                        JsonNode value = flat.get(column);
                        rowMap.put(column, value == null ? NullNode.getInstance() : value);
                    }
                } else {
                    for (String column : columns) {
                        JsonNode value = lookupColumn(row, column);
                        rowMap.put(column, value == null ? NullNode.getInstance() : value);
                    }
                }
            } else {
                for (int i = 0; i < columns.size(); i++) {
                    rowMap.put(columns.get(i),
                            i == 0 ? row : NullNode.getInstance());
                }
            }
            mapped.add(rowMap);
        }
        return mapped;
    }

    private void flattenRow(JsonNode row, String prefix, LinkedHashMap<String, JsonNode> out) {
        if (row == null || !row.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = row.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            JsonNode value = entry.getValue();
            if (value != null && value.isObject() && !value.isEmpty()) {
                int before = out.size();
                flattenRow(value, key, out);
                if (out.size() == before) {
                    out.put(key, value);
                }
            } else {
                out.put(key, value == null ? NullNode.getInstance() : value);
            }
        }
    }

    private JsonNode lookupColumn(JsonNode row, String column) {
        JsonNode direct = row.get(column);
        if (direct != null) {
            return direct;
        }
        if (column == null || column.indexOf('.') < 0) {
            return null;
        }
        JsonNode current = row;
        for (String segment : column.split("\\.", -1)) {
            if (current == null || !current.isObject()) {
                return null;
            }
            current = current.get(segment);
        }
        return current;
    }

    private String formatCell(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? "true" : "false";
        }
        if (node.isNumber()) {
            if (node.isIntegralNumber()) {
                return node.bigIntegerValue().toString();
            }
            BigDecimal decimal = node.decimalValue();
            return decimal == null ? node.asText() : decimal.toPlainString();
        }
        return compactJson(node);
    }

    private Object previewValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            return truncatePreviewString(node.textValue(), MAX_PREVIEW_STRING_CHARS);
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isNumber()) {
            return node.numberValue();
        }
        return truncatePreviewString(compactJson(node), MAX_PREVIEW_STRING_CHARS);
    }

    private List<Map<String, Object>> fitPreviewRows(List<Map<String, Object>> rows) {
        if (rows == null) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> result = new ArrayList<>(rows);
        while (result.size() > 1 && jsonBytes(result) > MAX_PREVIEW_BYTES) {
            result.remove(result.size() - 1);
        }
        if (!result.isEmpty() && jsonBytes(result) > MAX_PREVIEW_BYTES) {
            Map<String, Object> single = result.get(0);
            int limit = MAX_PREVIEW_STRING_CHARS;
            while (jsonBytes(result) > MAX_PREVIEW_BYTES && limit > 0) {
                limit = limit / 2;
                for (Map.Entry<String, Object> entry : single.entrySet()) {
                    if (entry.getValue() instanceof String text) {
                        entry.setValue(truncatePreviewString(text, limit));
                    }
                }
            }
            while (jsonBytes(result) > MAX_PREVIEW_BYTES && !single.isEmpty()) {
                String lastKey = null;
                for (String key : single.keySet()) {
                    lastKey = key;
                }
                if (lastKey == null) {
                    break;
                }
                single.remove(lastKey);
            }
        }
        return result;
    }

    private int jsonBytes(Object value) {
        try {
            return objectMapper.writeValueAsBytes(value).length;
        } catch (Exception failure) {
            return Integer.MAX_VALUE;
        }
    }

    private static String truncatePreviewString(String text, int maxCodePoints) {
        if (text == null) {
            return null;
        }
        int codePoints = text.codePointCount(0, text.length());
        if (codePoints <= maxCodePoints) {
            return text;
        }
        if (maxCodePoints <= 0) {
            return TRUNCATION_SUFFIX;
        }
        int end = text.offsetByCodePoints(0, maxCodePoints);
        return text.substring(0, end) + TRUNCATION_SUFFIX;
    }

    // ------------------------------------------------------------------
    // 非表格 JSON 结果
    // ------------------------------------------------------------------

    private ShapeOutcome shapeJson(JsonNode data) {
        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(data);
        } catch (Exception serializeFailure) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("retryable", false);
            return ShapeOutcome.error("TOOL_ERROR", "结果无法序列化为 JSON", details);
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (bytes.length > RESULT_MAX_BYTES) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("total_bytes", bytes.length);
            details.put("preview_text", previewText(text));
            details.put("retryable", false);
            return ShapeOutcome.error("RESULT_TOO_LARGE",
                    "结果超过 16 MiB 软上限，无法写入 JSON 文件；请缩小查询范围（如缩短日期区间、"
                            + "减少 topK 或分批查询）后重试", details);
        }
        String datasetId = blankToNull(textOrNull(data, "dataset_id"));
        Integer datasetNumber = integral(data.get("agent_run_dataset_id"));
        return new ShapeOutcome(true, null, null, Map.of(), bytes, "json", List.of(), 1,
                null, false, false, bytes.length, null, previewText(text), null,
                datasetId, datasetNumber, null, false);
    }

    /** JSON 文本前 2000 个码点；超出时末尾加省略号。 */
    public static String previewText(String text) {
        if (text == null) {
            return "";
        }
        int codePoints = text.codePointCount(0, text.length());
        if (codePoints <= MAX_PREVIEW_TEXT_CHARS) {
            return text;
        }
        int end = text.offsetByCodePoints(0, MAX_PREVIEW_TEXT_CHARS);
        return text.substring(0, end) + "…";
    }

    // ------------------------------------------------------------------
    // 响应信封
    // ------------------------------------------------------------------

    /** 根据整形结果组装成功信封，并把整体 JSON 控制在 8 KB 以内。 */
    public String buildSuccessEnvelope(ShapeOutcome outcome, String capability,
                                       String outputFileName, String writtenPath,
                                       Integer writtenSizeBytes) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("capability", capability);
        String path = writtenPath == null || writtenPath.isBlank()
                ? "/sandbox/workspace/" + outputFileName : writtenPath;
        data.put("path", path);
        data.put("format", outcome.format());
        data.put("columns", outcome.columns() == null ? List.of() : new ArrayList<>(outcome.columns()));
        data.put("row_count", outcome.rowCount());
        data.put("total_row_count", outcome.totalRowCount());
        data.put("truncated", outcome.truncated());
        int sizeBytes = writtenSizeBytes != null && writtenSizeBytes >= 0
                ? writtenSizeBytes : outcome.sizeBytes();
        data.put("size_bytes", sizeBytes);
        data.put("preview_rows", "csv".equals(outcome.format()) && outcome.previewRows() != null
                ? new ArrayList<>(outcome.previewRows()) : null);
        data.put("preview_text", "json".equals(outcome.format()) ? outcome.previewText() : null);
        data.put("note", outcome.note());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("dataset_id", outcome.datasetId());
        meta.put("dataset_number", outcome.datasetNumber());
        meta.put("row_cap", outcome.rowCap());
        meta.put("truncated_by_source", outcome.truncatedBySource());
        meta.put("truncated_by_size", outcome.truncatedBySize());
        data.put("meta", meta);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("tool", TOOL_NAME);
        payload.put("data", data);
        payload.put("error", null);
        String json = writePayload(payload);
        int guard = 0;
        while (json.getBytes(StandardCharsets.UTF_8).length > MAX_ENVELOPE_BYTES && guard++ < 200) {
            if (data.get("preview_rows") instanceof List<?> preview && !preview.isEmpty()) {
                List<Object> shrunk = new ArrayList<>(preview);
                shrunk.remove(shrunk.size() - 1);
                data.put("preview_rows", shrunk);
                json = writePayload(payload);
                continue;
            }
            if (data.get("preview_text") instanceof String previewText && !previewText.isEmpty()) {
                int codePoints = previewText.codePointCount(0, previewText.length());
                int next = Math.max(0, codePoints / 2);
                data.put("preview_text", next == 0 ? ""
                        : previewText.substring(0, previewText.offsetByCodePoints(0, next)));
                json = writePayload(payload);
                continue;
            }
            if (data.get("columns") instanceof List<?> columns && !columns.isEmpty()) {
                List<Object> shrunk = new ArrayList<>(columns);
                shrunk.remove(shrunk.size() - 1);
                data.put("columns", shrunk);
                json = writePayload(payload);
                continue;
            }
            break;
        }
        return json;
    }

    private String writePayload(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception failure) {
            return "{\"ok\":false,\"tool\":\"" + TOOL_NAME
                    + "\",\"data\":{},\"error\":{\"code\":\"JSON_SERIALIZE_ERROR\","
                    + "\"message\":\"结果信封序列化失败\",\"details\":{\"retryable\":false}}}";
        }
    }

    // ------------------------------------------------------------------
    // 通用小工具
    // ------------------------------------------------------------------

    private boolean resolveTruncatedBySource(JsonNode data, int sourceRowsSize) {
        if (booleanTrue(data.get("truncated")) || booleanTrue(data.get("truncated_by_source"))) {
            return true;
        }
        Integer rowsInt = integral(data.get("rows"));
        if (rowsInt != null && rowsInt > sourceRowsSize) {
            return true;
        }
        Integer rowCount = integral(data.get("row_count"));
        if (rowCount != null && rowCount > sourceRowsSize) {
            return true;
        }
        Integer count = integral(data.get("count"));
        if (count != null && count > sourceRowsSize) {
            return true;
        }
        Integer limit = integral(data.get("limit"));
        return limit != null && limit > 0 && sourceRowsSize >= limit;
    }

    private Integer sourceTotal(JsonNode data) {
        Integer rowsInt = integral(data.get("rows"));
        if (rowsInt != null) {
            return rowsInt;
        }
        Integer rowCount = integral(data.get("row_count"));
        if (rowCount != null) {
            return rowCount;
        }
        return integral(data.get("count"));
    }

    private static boolean booleanTrue(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.isTextual() && "true".equalsIgnoreCase(node.textValue().trim());
    }

    private static Integer integral(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.intValue();
        }
        if (node.isTextual()) {
            try {
                return Integer.parseInt(node.textValue().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode data, String key) {
        if (data == null || !data.isObject()) {
            return null;
        }
        JsonNode node = data.get(key);
        if (node == null || !node.isTextual()) {
            return null;
        }
        return blankToNull(node.textValue());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String compactJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception failure) {
            return "";
        }
    }

    /** RFC 4180 CSV 解析：支持引号、转义引号与单元格内换行。 */
    static List<List<String>> parseCsv(String text) {
        List<List<String>> records = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return records;
        }
        List<String> current = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int i = 0;
        int length = text.length();
        while (i < length) {
            char ch = text.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < length && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i += 2;
                        continue;
                    }
                    inQuotes = false;
                    i++;
                    continue;
                }
                field.append(ch);
                i++;
                continue;
            }
            if (ch == '"') {
                inQuotes = true;
                i++;
                continue;
            }
            if (ch == ',') {
                current.add(field.toString());
                field.setLength(0);
                i++;
                continue;
            }
            if (ch == '\r' || ch == '\n') {
                current.add(field.toString());
                field.setLength(0);
                records.add(current);
                current = new ArrayList<>();
                if (ch == '\r' && i + 1 < length && text.charAt(i + 1) == '\n') {
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            field.append(ch);
            i++;
        }
        if (field.length() > 0 || !current.isEmpty()) {
            current.add(field.toString());
            records.add(current);
        }
        return records;
    }
}
