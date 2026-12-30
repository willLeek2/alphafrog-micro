package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 统一业务数据入口结果整形：CSV、JSON、数据集读取、16 MiB 截断、预览与信封。 */
class BusinessDataResultShaperTest {

    private static final String RUN_ID = "run-shaper";

    private final BusinessDataResultShaper shaper =
            new BusinessDataResultShaper(BusinessDataEntryTestSupport.MAPPER, null);

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 内联表格 CSV
    // ------------------------------------------------------------------

    @Test
    void inlineTableWritesRfc4180CsvWithCrlfAndNoBom() throws Exception {
        JsonNode data = json("{\"columns\":[\"name\",\"note\"],"
                + "\"rows\":[[\"a,b\",\"say \\\"hi\\\"\\nline2\"],[\"plain\",null]]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_daily", data, "rows", true);

        assertTrue(outcome.ok());
        assertEquals("csv", outcome.format());
        String expected = "name,note\r\n\"a,b\",\"say \"\"hi\"\"\nline2\"\r\nplain,\r\n";
        assertEquals(expected, new String(outcome.fileBytes(), StandardCharsets.UTF_8));
        assertFalse(outcome.fileBytes()[0] == (byte) 0xEF, "CSV 不得带 UTF-8 BOM");
        assertEquals(2, outcome.rowCount());
        assertEquals(2, outcome.totalRowCount());
        assertFalse(outcome.truncated());
        assertNull(outcome.note());
    }

    @Test
    void rowsArrayUsesColumnsAndFormatsNumbersAndNulls() throws Exception {
        JsonNode data = json("{\"columns\":[\"c1\",\"c2\"],"
                + "\"rows\":[[12345678901234567890,\"x\"],[null,1.5]]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("market_db_query", data, "rows", true);

        assertTrue(outcome.ok());
        String csv = new String(outcome.fileBytes(), StandardCharsets.UTF_8);
        assertEquals("c1,c2\r\n12345678901234567890,x\r\n,1.5\r\n", csv);
        assertEquals(2, outcome.previewRows().size());
        assertEquals("12345678901234567890",
                String.valueOf(outcome.previewRows().get(0).get("c1")));
        assertNull(outcome.previewRows().get(1).get("c1"));
    }

    @Test
    void nestedObjectsFlattenToDotPathsAndArraysRenderAsCompactJson() throws Exception {
        JsonNode data = json("{\"items\":[{"
                + "\"ts_code\":\"600519.SH\","
                + "\"profile\":{\"name\":\"茅台\",\"tags\":[\"a\",\"b\"]},"
                + "\"score\":1.5,\"active\":true,\"empty\":null}]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_search", data, "items", true);

        assertTrue(outcome.ok());
        assertEquals(List.of("ts_code", "profile.name", "profile.tags", "score", "active", "empty"),
                outcome.columns());
        String csv = new String(outcome.fileBytes(), StandardCharsets.UTF_8);
        assertEquals("ts_code,profile.name,profile.tags,score,active,empty\r\n"
                + "600519.SH,茅台,\"[\"\"a\"\",\"\"b\"\"]\",1.5,true,\r\n", csv);
        Map<String, Object> row = outcome.previewRows().get(0);
        assertEquals("茅台", row.get("profile.name"));
        assertEquals("[\"a\",\"b\"]", row.get("profile.tags"));
        assertEquals(true, row.get("active"));
        assertNull(row.get("empty"));
    }

    @Test
    void emptyRowsWritesHeaderOnlyCsv() throws Exception {
        JsonNode data = json("{\"columns\":[\"a\",\"b\"],\"rows\":[]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("query_dataset", data, "rows", true);

        assertTrue(outcome.ok());
        assertEquals("a,b\r\n", new String(outcome.fileBytes(), StandardCharsets.UTF_8));
        assertEquals(0, outcome.rowCount());
        assertEquals(0, outcome.totalRowCount());
        assertTrue(outcome.previewRows().isEmpty());
        assertEquals(List.of("a", "b"), outcome.columns());
    }

    @Test
    void fieldsProvideColumnOrderWhenNoColumnsKey() throws Exception {
        JsonNode data = json("{\"fields\":[\"b\",\"a\"],\"preview_rows\":[{\"a\":1,\"b\":2}]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_daily", data, "preview_rows", true);

        assertTrue(outcome.ok());
        assertEquals(List.of("b", "a"), outcome.columns());
        assertEquals("b,a\r\n2,1\r\n", new String(outcome.fileBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void previewRowsAreCappedAndStringsTruncatedWithSuffix() throws Exception {
        String longValue = "长".repeat(300);
        JsonNode data = json("{\"columns\":[\"c0\",\"c1\"],\"rows\":["
                + "[\"" + longValue + "\",1],[\"v\",2],[\"v\",3],[\"v\",4],[\"v\",5],[\"v\",6],[\"v\",7],[\"v\",8]]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_daily", data, "rows", true);

        assertTrue(outcome.ok());
        assertEquals(5, outcome.previewRows().size());
        Object first = outcome.previewRows().get(0).get("c0");
        assertTrue(first instanceof String);
        String text = (String) first;
        assertTrue(text.endsWith("…（已截断）"), text);
        assertEquals(200 + "…（已截断）".codePointCount(0, "…（已截断）".length()),
                text.codePointCount(0, text.length()));

        String envelope = shaper.buildSuccessEnvelope(outcome, "stock_daily", "out.csv",
                "/sandbox/workspace/out.csv", outcome.sizeBytes());
        JsonNode envelopeNode = json(envelope);
        assertTrue(envelopeNode.path("ok").asBoolean());
        assertTrue(envelopeNode.path("data").path("preview_rows").size() <= 5);
        int previewBytes = BusinessDataEntryTestSupport.MAPPER.writeValueAsBytes(
                envelopeNode.path("data").path("preview_rows")).length;
        assertTrue(previewBytes <= BusinessDataResultShaper.MAX_PREVIEW_BYTES,
                "预览序列化应 ≤4000 字节，实际 " + previewBytes);
    }

    @Test
    void envelopeStaysWithinEightKilobytes() throws Exception {
        StringBuilder columns = new StringBuilder();
        StringBuilder row = new StringBuilder();
        for (int c = 0; c < 30; c++) {
            if (c > 0) {
                columns.append(',');
                row.append(',');
            }
            columns.append("\"column_").append(c).append("_").append("名".repeat(20)).append("\"");
            row.append("\"").append("值".repeat(300)).append("\"");
        }
        JsonNode data = json("{\"columns\":[" + columns + "],\"rows\":[[" + row + "]]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_daily", data, "rows", true);
        assertTrue(outcome.ok());

        String envelope = shaper.buildSuccessEnvelope(outcome, "stock_daily", "out.csv",
                "/sandbox/workspace/out.csv", outcome.sizeBytes());
        assertTrue(envelope.getBytes(StandardCharsets.UTF_8).length
                <= BusinessDataResultShaper.MAX_ENVELOPE_BYTES);
        JsonNode node = json(envelope);
        assertEquals("csv", node.path("data").path("format").asText());
    }

    // ------------------------------------------------------------------
    // 16 MiB 软上限
    // ------------------------------------------------------------------

    @Test
    void tableExactlyAtLimitIsWrittenInFull() throws Exception {
        int payloadLength = BusinessDataResultShaper.RESULT_MAX_BYTES - 5;
        JsonNode data = json("{\"columns\":[\"a\"],\"rows\":[[\""
                + "a".repeat(payloadLength) + "\"]]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_daily", data, "rows", true);

        assertTrue(outcome.ok());
        assertEquals(BusinessDataResultShaper.RESULT_MAX_BYTES, outcome.fileBytes().length);
        assertEquals(1, outcome.rowCount());
        assertEquals(1, outcome.totalRowCount());
        assertFalse(outcome.truncated());
        assertEquals(false, envelopeMeta(outcome).path("truncated_by_size").asBoolean(true));
    }

    @Test
    void tableOneByteOverLimitTruncatesWholeRowsAndKeepsTotals() throws Exception {
        int payloadLength = BusinessDataResultShaper.RESULT_MAX_BYTES - 6;
        JsonNode data = json("{\"columns\":[\"a\"],\"rows\":[[\""
                + "a".repeat(payloadLength) + "\"],[\"b\"]]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_daily", data, "rows", true);

        assertTrue(outcome.ok());
        assertEquals(BusinessDataResultShaper.RESULT_MAX_BYTES - 1, outcome.fileBytes().length);
        assertEquals(1, outcome.rowCount());
        assertEquals(2, outcome.totalRowCount());
        assertTrue(outcome.truncated());
        assertTrue(outcome.note().contains("前 1 行（共 2 行）"), outcome.note());
        assertEquals(1, outcome.previewRows().size());
        assertEquals(1, outcome.truncatedBySize() ? 1 : 0);
        String envelope = shaper.buildSuccessEnvelope(outcome, "stock_daily", "out.csv",
                "/sandbox/workspace/out.csv", outcome.sizeBytes());
        JsonNode node = json(envelope);
        assertTrue(node.path("data").path("truncated").asBoolean());
        assertEquals(1, node.path("data").path("row_count").asInt());
        assertEquals(2, node.path("data").path("total_row_count").asInt());
        assertTrue(node.path("data").path("meta").path("truncated_by_size").asBoolean());
        assertTrue(node.path("data").path("note").asText().contains("16 MiB"));
    }

    @Test
    void singleRowOverLimitReturnsResultTooLargeWithoutFile() throws Exception {
        JsonNode data = json("{\"columns\":[\"a\"],\"rows\":[[\""
                + "a".repeat(BusinessDataResultShaper.RESULT_MAX_BYTES) + "\"]]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("stock_daily", data, "rows", true);

        assertFalse(outcome.ok());
        assertEquals("RESULT_TOO_LARGE", outcome.errorCode());
        assertNull(outcome.fileBytes());
        assertTrue(((Number) outcome.errorDetails().get("total_bytes")).longValue()
                > BusinessDataResultShaper.RESULT_MAX_BYTES);
        assertEquals(false, outcome.errorDetails().get("retryable"));
    }

    @Test
    void jsonOverLimitReturnsResultTooLargeWithPreviewText() throws Exception {
        String blob = "x".repeat(BusinessDataResultShaper.RESULT_MAX_BYTES + 50);
        JsonNode data = json("{\"content\":\"" + blob + "\"}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("load_document", data, null, false);

        assertFalse(outcome.ok());
        assertEquals("RESULT_TOO_LARGE", outcome.errorCode());
        assertNull(outcome.fileBytes());
        assertTrue(((Number) outcome.errorDetails().get("total_bytes")).longValue()
                > BusinessDataResultShaper.RESULT_MAX_BYTES);
        String preview = (String) outcome.errorDetails().get("preview_text");
        assertEquals(2000 + 1, preview.codePointCount(0, preview.length()));
        assertTrue(preview.endsWith("…"));
    }

    @Test
    void previewTextTruncatesOnCodePointBoundary() {
        String emojis = "😀".repeat(2001);
        String preview = BusinessDataResultShaper.previewText(emojis);
        assertEquals(2000, preview.substring(0, preview.length() - 1).codePointCount(
                0, preview.length() - 1));
        assertTrue(preview.endsWith("…"));
        assertFalse(Character.isHighSurrogate(preview.charAt(preview.length() - 2)));
        assertEquals("abc", BusinessDataResultShaper.previewText("abc"));
        assertEquals("", BusinessDataResultShaper.previewText(null));
    }

    // ------------------------------------------------------------------
    // 数据集落盘型
    // ------------------------------------------------------------------

    @Test
    void datasetCsvIsCopiedWithMetadataAndResolvedByRunLevelNumber() throws Exception {
        Path csv = tempDir.resolve("ds.csv");
        Files.writeString(csv, "ts_code,trade_date,close\r\n600519.SH,20260101,1500.5\r\n"
                + "600519.SH,20260102,1510.0\r\n", StandardCharsets.UTF_8);
        AgentRunDatasetRegistry registry = registryWith(
                AgentRunDatasetEntry.forDataset(2, "ds-orig", csv.toString(), "600519.SH", "a.csv"));
        BusinessDataResultShaper datasetShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, registry);
        JsonNode data = json("{\"dataset_id\":\"2\",\"rows\":2,"
                + "\"fields\":[\"ts_code\",\"trade_date\",\"close\"],"
                + "\"preview_rows\":[{\"ts_code\":\"600519.SH\",\"trade_date\":\"20260101\",\"close\":1500.5}]}");

        BusinessDataResultShaper.ShapeOutcome outcome = datasetShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("stock_daily", data, RUN_ID, "preview_rows", true));

        assertTrue(outcome.ok(), outcome.errorMessage());
        String expected = "ts_code,trade_date,close\r\n600519.SH,20260101,1500.5\r\n"
                + "600519.SH,20260102,1510.0\r\n";
        assertEquals(expected, new String(outcome.fileBytes(), StandardCharsets.UTF_8));
        assertEquals(2, outcome.rowCount());
        assertEquals(2, outcome.totalRowCount());
        assertEquals("2", outcome.datasetId());
        assertEquals(2, outcome.datasetNumber().intValue());
        assertEquals(2, outcome.previewRows().size());

        String envelope = datasetShaper.buildSuccessEnvelope(outcome, "stock_daily", "stock_daily.csv",
                "/sandbox/workspace/stock_daily.csv", outcome.sizeBytes());
        JsonNode meta = json(envelope).path("data").path("meta");
        assertEquals("2", meta.path("dataset_id").asText());
        assertEquals(2, meta.path("dataset_number").asInt());
    }

    @Test
    void datasetCsvWithoutFieldsUsesCsvHeaderAsColumns() throws Exception {
        Path csv = tempDir.resolve("fin.csv");
        Files.writeString(csv, "report_type,revenue\r\nincome,100\r\n", StandardCharsets.UTF_8);
        AgentRunDatasetRegistry registry = registryWith(
                AgentRunDatasetEntry.forDataset(1, "fin-1", csv.toString(), "600519.SH", "fin.csv"));
        BusinessDataResultShaper datasetShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, registry);
        JsonNode data = json("{\"dataset_id\":\"fin-1\",\"count\":1,\"items\":[{\"report_type\":\"income\"}]}");

        BusinessDataResultShaper.ShapeOutcome outcome = datasetShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("financial_report", data, RUN_ID, "items", true));

        assertTrue(outcome.ok(), outcome.errorMessage());
        assertEquals(List.of("report_type", "revenue"), outcome.columns());
        assertEquals(1, outcome.totalRowCount());
        assertEquals("income,100\r\n", new String(outcome.fileBytes(), StandardCharsets.UTF_8)
                .substring("report_type,revenue\r\n".length()));
        assertEquals(1, outcome.datasetNumber().intValue());
    }

    @Test
    void datasetJsonResultsBecomeCsvTable() throws Exception {
        Path jsonFile = tempDir.resolve("data.json");
        Files.writeString(jsonFile, "{\"results\":[{\"ts_code\":\"600519.SH\",\"name\":\"茅台\"},"
                + "{\"ts_code\":\"000001.SZ\",\"name\":\"平安\"}]}", StandardCharsets.UTF_8);
        AgentRunDatasetRegistry registry = registryWith(
                AgentRunDatasetEntry.forDataset(1, "adv-json", jsonFile.toString(), "query", "adv.json"));
        BusinessDataResultShaper datasetShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, registry);
        JsonNode data = json("{\"dataset_id\":\"adv-json\",\"row_count\":2,"
                + "\"preview_rows\":[{\"ts_code\":\"600519.SH\",\"name\":\"茅台\"}]}");

        BusinessDataResultShaper.ShapeOutcome outcome = datasetShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("index_search", data, RUN_ID, "items", true));

        assertTrue(outcome.ok(), outcome.errorMessage());
        assertEquals(List.of("ts_code", "name"), outcome.columns());
        assertEquals("ts_code,name\r\n600519.SH,茅台\r\n000001.SZ,平安\r\n",
                new String(outcome.fileBytes(), StandardCharsets.UTF_8));
        assertEquals(2, outcome.totalRowCount());
    }

    @Test
    void datasetReadFailureFallsBackToPreviewRowsLimitedToFive() throws Exception {
        AgentRunDatasetRegistry registry = registryWith(
                AgentRunDatasetEntry.forDataset(3, "missing-file",
                        tempDir.resolve("not-exist.csv").toString(), "600519.SH", "m.csv"));
        BusinessDataResultShaper datasetShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, registry);
        StringBuilder previewRows = new StringBuilder();
        for (int i = 1; i <= 8; i++) {
            if (i > 1) {
                previewRows.append(',');
            }
            previewRows.append("{\"trade_date\":\"2026010").append(i).append("\",\"close\":")
                    .append(100 + i).append('}');
        }
        JsonNode data = json("{\"dataset_id\":\"missing-file\",\"rows\":100,\"fields\":[\"trade_date\",\"close\"],"
                + "\"preview_rows\":[" + previewRows + "]}");

        BusinessDataResultShaper.ShapeOutcome outcome = datasetShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("stock_daily", data, RUN_ID, "preview_rows", true));

        assertTrue(outcome.ok(), outcome.errorMessage());
        assertEquals(5, outcome.rowCount());
        assertEquals(100, outcome.totalRowCount());
        assertTrue(outcome.truncatedBySource());
        assertEquals(5, outcome.previewRows().size());
        assertEquals(3, outcome.datasetNumber().intValue());
        String envelope = datasetShaper.buildSuccessEnvelope(outcome, "stock_daily", "x.csv",
                null, outcome.sizeBytes());
        JsonNode meta = json(envelope).path("data").path("meta");
        assertTrue(meta.path("truncated_by_source").asBoolean());
        assertEquals(3, meta.path("dataset_number").asInt());
    }

    @Test
    void datasetMustBelongToCurrentRunAndBeDatasetEntry() throws Exception {
        Path csv = tempDir.resolve("x.csv");
        Files.writeString(csv, "a\r\n1\r\n", StandardCharsets.UTF_8);
        JsonNode data = json("{\"dataset_id\":\"1\",\"rows\":1,\"preview_rows\":[{\"a\":1}]}");

        // 未登记
        AgentRunDatasetRegistry empty = mock(AgentRunDatasetRegistry.class);
        when(empty.snapshot(RUN_ID)).thenReturn(AgentRunDatasetSnapshot.empty());
        BusinessDataResultShaper emptyShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, empty);
        BusinessDataResultShaper.ShapeOutcome missing = emptyShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("stock_daily", data, RUN_ID, "preview_rows", true));
        assertEquals("DATASET_RESOLVE_FAILED", missing.errorCode());

        // 其它运行的登记表
        AgentRunDatasetRegistry otherRun = mock(AgentRunDatasetRegistry.class);
        when(otherRun.snapshot("other-run")).thenReturn(new AgentRunDatasetSnapshot(
                List.of(AgentRunDatasetEntry.forDataset(1, "ds-x", csv.toString(), "t", "s.csv")), List.of()));
        when(otherRun.snapshot(RUN_ID)).thenReturn(AgentRunDatasetSnapshot.empty());
        BusinessDataResultShaper otherShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, otherRun);
        assertEquals("DATASET_RESOLVE_FAILED", otherShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("stock_daily", data, RUN_ID, "preview_rows", true))
                .errorCode());

        // 平台对象条目
        AgentRunDatasetRegistry platformRegistry = registryWith(
                AgentRunDatasetEntry.forPlatformObject(1, "ds_plat", csv.toString(), "t", "s.csv"));
        BusinessDataResultShaper platformShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, platformRegistry);
        assertEquals("DATASET_RESOLVE_FAILED", platformShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("stock_daily", data, RUN_ID, "preview_rows", true))
                .errorCode());

        // manifest 条目
        AgentRunDatasetRegistry manifestRegistry = registryWith(
                AgentRunDatasetEntry.forManifest(1, "mf-1", csv.toString(), "t", "m.csv", List.of()));
        BusinessDataResultShaper manifestShaper = new BusinessDataResultShaper(
                BusinessDataEntryTestSupport.MAPPER, manifestRegistry);
        assertEquals("DATASET_RESOLVE_FAILED", manifestShaper.shape(
                new BusinessDataResultShaper.ShapeRequest("stock_daily", data, RUN_ID, "preview_rows", true))
                .errorCode());
    }

    // ------------------------------------------------------------------
    // 非表格 JSON 与样例
    // ------------------------------------------------------------------

    @Test
    void jsonResultKeepsWholeDataAndPreviewText() throws Exception {
        JsonNode data = json("{\"content\":\"正文内容\",\"next_cursor\":\"c2\",\"truncated\":false,"
                + "\"dataset_id\":\"ds-embedded\",\"agent_run_dataset_id\":4}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("load_document", data, null, false);

        assertTrue(outcome.ok());
        assertEquals("json", outcome.format());
        assertEquals(1, outcome.rowCount());
        assertNull(outcome.totalRowCount());
        assertTrue(outcome.columns().isEmpty());
        assertNull(outcome.previewRows());
        assertEquals("{\"content\":\"正文内容\",\"next_cursor\":\"c2\",\"truncated\":false,"
                + "\"dataset_id\":\"ds-embedded\",\"agent_run_dataset_id\":4}", outcome.previewText());
        assertEquals(4, outcome.datasetNumber().intValue());
        String envelope = shaper.buildSuccessEnvelope(outcome, "load_document", "doc.json",
                "/sandbox/workspace/doc.json", outcome.sizeBytes());
        JsonNode node = json(envelope);
        assertTrue(node.path("data").path("preview_rows").isNull());
        assertEquals(outcome.previewText(), node.path("data").path("preview_text").asText());
        assertEquals("ds-embedded", node.path("data").path("meta").path("dataset_id").asText());
    }

    @Test
    void queryMarketDbSampleKeepsRowCapAndSourceTruncation() throws Exception {
        JsonNode data = json("{\"columns\":[\"a\"],\"rows\":[[1]],\"row_count\":10,"
                + "\"row_cap\":1000,\"truncated\":true}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("market_db_query", data, "rows", true);

        assertTrue(outcome.ok());
        assertEquals(1, outcome.rowCount());
        assertEquals(10, outcome.totalRowCount());
        assertEquals(1000, outcome.rowCap());
        assertTrue(outcome.truncatedBySource());
        String envelope = shaper.buildSuccessEnvelope(outcome, "market_db_query", "db.csv",
                "/sandbox/workspace/db.csv", outcome.sizeBytes());
        JsonNode meta = json(envelope).path("data").path("meta");
        assertEquals(1000, meta.path("row_cap").asInt());
        assertTrue(meta.path("truncated_by_source").asBoolean());
    }

    @Test
    void usMarketNewsSampleUsesItemsAsRows() throws Exception {
        JsonNode data = json("{\"count\":2,\"items\":[{\"id\":1,\"title\":\"t1\"},{\"id\":2,\"title\":\"t2\"}]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("us_market_news", data, "items", true);

        assertTrue(outcome.ok());
        assertEquals(List.of("id", "title"), outcome.columns());
        assertEquals("id,title\r\n1,t1\r\n2,t2\r\n", new String(outcome.fileBytes(), StandardCharsets.UTF_8));
        assertEquals(2, outcome.totalRowCount());
        assertEquals(2, outcome.previewRows().size());
    }

    @Test
    void tableShapeWithOnlyPreviewAndIntegerRowsMarksSourceTruncation() throws Exception {
        JsonNode data = json("{\"rows\":20,\"preview_rows\":[{\"trade_date\":\"20260101\",\"adj_factor\":1.0}]}");
        BusinessDataResultShaper.ShapeOutcome outcome = shape("etf_adj", data, "preview_rows", true);

        assertTrue(outcome.ok());
        assertEquals(1, outcome.rowCount());
        assertEquals(20, outcome.totalRowCount());
        assertTrue(outcome.truncatedBySource());
        assertEquals(List.of("trade_date", "adj_factor"), outcome.columns());
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private BusinessDataResultShaper.ShapeOutcome shape(String capability, JsonNode data,
                                                        String rowKey, boolean table) {
        return shaper.shape(new BusinessDataResultShaper.ShapeRequest(
                capability, data, RUN_ID, rowKey, table));
    }

    private JsonNode envelopeMeta(BusinessDataResultShaper.ShapeOutcome outcome) throws Exception {
        String envelope = shaper.buildSuccessEnvelope(outcome, "stock_daily", "out.csv",
                "/sandbox/workspace/out.csv", outcome.sizeBytes());
        return json(envelope).path("data").path("meta");
    }

    private static AgentRunDatasetRegistry registryWith(AgentRunDatasetEntry entry) {
        AgentRunDatasetRegistry registry = mock(AgentRunDatasetRegistry.class);
        when(registry.snapshot(RUN_ID)).thenReturn(
                new AgentRunDatasetSnapshot(List.of(entry), List.of()));
        if (entry.isDataset()) {
            when(registry.findDatasetByNumber(RUN_ID, entry.number()))
                    .thenReturn(java.util.Optional.of(entry));
        }
        if (entry.isManifest()) {
            when(registry.findManifestByNumber(RUN_ID, entry.number()))
                    .thenReturn(java.util.Optional.of(entry));
        }
        return registry;
    }

    private static JsonNode json(String text) {
        return BusinessDataEntryTestSupport.parse(text);
    }
}
