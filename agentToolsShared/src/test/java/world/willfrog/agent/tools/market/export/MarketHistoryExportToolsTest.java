package world.willfrog.agent.tools.market.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.alphafrogmicro.common.datasource.MarketDbQuerySourceSelector;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketHistoryExportToolsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void failureDoesNotRegisterAndOmitsManifestId() throws Exception {
        DatasetRegistry registry = mock(DatasetRegistry.class);
        when(registry.isEnabled()).thenReturn(true);
        ManifestWriter manifestWriter = mock(ManifestWriter.class);
        when(manifestWriter.isEnabled()).thenReturn(true);
        AtomicInteger calls = new AtomicInteger();
        MarketHistoryParquetWriter writer = new MarketHistoryParquetWriter() {
            @Override
            long estimateBytes(DataSource dataSource, String sql) {
                return 1L;
            }

            @Override
            WriteResult write(DataSource dataSource, String sql, Path parquetFile) throws SQLException {
                try {
                    if (calls.incrementAndGet() == 2) {
                        throw new SQLException("boom");
                    }
                    Files.createDirectories(parquetFile.getParent());
                    Files.writeString(parquetFile, "parquet");
                    return new WriteResult(1, java.util.List.of("ts_code"));
                } catch (SQLException sqlException) {
                    throw sqlException;
                } catch (Exception failure) {
                    throw new SQLException(failure);
                }
            }
        };
        MarketHistoryExportTools tools = new MarketHistoryExportTools(
                objectMapper, registry, manifestWriter, writer);
        ReflectionTestUtils.setField(tools, "databaseFetchedPath", tempDir.toString());
        MarketDbQuerySourceSelector selector = mock(MarketDbQuerySourceSelector.class);
        when(selector.available()).thenReturn(true);
        when(selector.activeSource()).thenReturn(
                new MarketDbQuerySourceSelector.ActiveSource(mock(DataSource.class), true));
        ReflectionTestUtils.setField(tools, "marketDbQuerySourceSelector", selector);

        String json = tools.exportMarketHistory(2024, 2025, "stock_daily", true);
        JsonNode root = objectMapper.readTree(json);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("EXPORT_WRITE_FAILED", root.path("error").path("code").asText());
        assertFalse(root.path("data").has("manifest_dataset_id"));
        verify(registry, never()).registerDataset(anyString(), anyString(), anyString(), anyString(),
                anyList(), anyString(), anyInt(), anyString(), anyString());
        verify(manifestWriter, never()).writeManifest(anyString(), anyString(), anyString(), any(), anyInt(), anyList());
        try (var stream = Files.walk(tempDir)) {
            assertEquals(0, stream.filter(Files::isRegularFile).count(), "失败后未登记的分片文件应被删除");
        }
    }

    @Test
    void successRegistersAfterAllShardsAndKeepsSandboxNote() throws Exception {
        DatasetRegistry registry = mock(DatasetRegistry.class);
        when(registry.isEnabled()).thenReturn(true);
        ManifestWriter manifestWriter = mock(ManifestWriter.class);
        when(manifestWriter.isEnabled()).thenReturn(true);
        when(manifestWriter.writeManifest(anyString(), anyString(), anyString(), any(), anyInt(), anyList()))
                .thenReturn("manifest-market_history_export-20250101-20250131-abcd1234");
        MarketHistoryParquetWriter writer = new MarketHistoryParquetWriter() {
            @Override
            long estimateBytes(DataSource dataSource, String sql) {
                return 1L;
            }

            @Override
            WriteResult write(DataSource dataSource, String sql, Path parquetFile) throws SQLException {
                try {
                    Files.createDirectories(parquetFile.getParent());
                    Files.writeString(parquetFile, "parquet");
                    return new WriteResult(3, java.util.List.of("ts_code", "trade_date"));
                } catch (Exception failure) {
                    throw new SQLException(failure);
                }
            }
        };
        MarketHistoryExportTools tools = new MarketHistoryExportTools(
                objectMapper, registry, manifestWriter, writer);
        ReflectionTestUtils.setField(tools, "databaseFetchedPath", tempDir.toString());
        MarketDbQuerySourceSelector selector = mock(MarketDbQuerySourceSelector.class);
        when(selector.available()).thenReturn(true);
        when(selector.activeSource()).thenReturn(
                new MarketDbQuerySourceSelector.ActiveSource(mock(DataSource.class), true));
        ReflectionTestUtils.setField(tools, "marketDbQuerySourceSelector", selector);

        String json = tools.exportMarketHistory(2025, 2025, "stock_list", true);
        JsonNode root = objectMapper.readTree(json);
        assertTrue(root.path("ok").asBoolean());
        assertTrue(root.path("data").path("sandbox_note").asText().contains("paths_dataset.csv"));
        assertTrue(root.path("data").has("manifest_dataset_id"));
        assertTrue(root.path("data").has("missing_days_summary"));
        verify(registry).registerDataset(eq("market_history_export"), anyString(), eq("20250101"), eq("20251231"),
                anyList(), anyString(), eq(3), eq("parquet"), anyString());
        verify(registry).registerManifest(eq("market_history_export"), eq("20250101"), eq("20251231"),
                anyList(), anyList(), anyString(), eq(1), eq(1), eq(0), eq(3));
    }

    @Test
    void estimateOverBudgetWithoutSplitOmitsManifest() throws Exception {
        DatasetRegistry registry = mock(DatasetRegistry.class);
        when(registry.isEnabled()).thenReturn(true);
        MarketHistoryParquetWriter writer = new MarketHistoryParquetWriter() {
            @Override
            long estimateBytes(DataSource dataSource, String sql) {
                return MarketHistoryExportPlanner.ESTIMATE_BUDGET_BYTES;
            }

            @Override
            WriteResult write(DataSource dataSource, String sql, Path parquetFile) {
                throw new AssertionError("超过预算时不应写盘");
            }
        };
        MarketHistoryExportTools tools = new MarketHistoryExportTools(
                objectMapper, registry, mock(ManifestWriter.class), writer);
        ReflectionTestUtils.setField(tools, "databaseFetchedPath", tempDir.toString());
        MarketDbQuerySourceSelector selector = mock(MarketDbQuerySourceSelector.class);
        when(selector.available()).thenReturn(true);
        when(selector.activeSource()).thenReturn(
                new MarketDbQuerySourceSelector.ActiveSource(mock(DataSource.class), true));
        ReflectionTestUtils.setField(tools, "marketDbQuerySourceSelector", selector);

        String json = tools.exportMarketHistory(2025, 2025, "trade_calendar", true);
        JsonNode root = objectMapper.readTree(json);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("EXPORT_OVER_BUDGET", root.path("error").path("code").asText());
        verify(registry, never()).registerDataset(anyString(), anyString(), anyString(), anyString(),
                anyList(), anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void unknownKindFailsWithoutTouchingRegistry() throws Exception {
        DatasetRegistry registry = mock(DatasetRegistry.class);
        MarketHistoryExportTools tools = new MarketHistoryExportTools(
                objectMapper, registry, mock(ManifestWriter.class));
        String json = tools.exportMarketHistory(2025, 2025, "not_a_kind", true);
        JsonNode root = objectMapper.readTree(json);
        assertEquals("EXPORT_KIND_UNKNOWN", root.path("error").path("code").asText());
        verify(registry, never()).isEnabled();
    }

    @Test
    void invalidYearRangeFailsBeforeTouchingMarketDb() throws Exception {
        DatasetRegistry registry = mock(DatasetRegistry.class);
        MarketHistoryExportTools tools = new MarketHistoryExportTools(
                objectMapper, registry, mock(ManifestWriter.class));
        String json = tools.exportMarketHistory(2016, 2025, "stock_daily", true);
        JsonNode root = objectMapper.readTree(json);
        assertEquals("EXPORT_INVALID_RANGE", root.path("error").path("code").asText());
        verify(registry, never()).isEnabled();
    }
}
