package world.willfrog.agent.platform.backtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.storage.AgentStoragePaths;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class BacktestInitialDatasetPreparerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN_ID = "run-backtest-ds";
    private static final String USER_ID = "user-1";

    @TempDir
    Path tempDir;

    private AgentRunMapper runMapper;
    private AgentRunDatasetRegistry datasetRegistry;
    private BacktestInitialDatasetPreparer preparer;

    @BeforeEach
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        datasetRegistry = mock(AgentRunDatasetRegistry.class);
        AgentStoragePaths storagePaths = new AgentStoragePaths(
                tempDir.resolve("ws").toString(),
                tempDir.resolve("art").toString(),
                tempDir.resolve("ds").toString(),
                tempDir.resolve("debug.log").toString());
        preparer = new BacktestInitialDatasetPreparer(JSON, runMapper, datasetRegistry, storagePaths);
    }

    @Test
    void ensurePreparedWritesSchemaAndRestoresDatasetNumberOne() throws Exception {
        AgentRun run = backtestRun(sampleContext());

        preparer.ensurePrepared(run);

        Path dataFile = tempDir.resolve("ds").resolve("backtest_initial").resolve(RUN_ID)
                .resolve(BacktestSceneSupport.INITIAL_STATE_FILE);
        Path metaFile = tempDir.resolve("ds").resolve("backtest_initial").resolve(RUN_ID)
                .resolve(BacktestSceneSupport.INITIAL_STATE_META_FILE);
        assertThat(Files.isRegularFile(dataFile)).isTrue();
        assertThat(Files.isRegularFile(metaFile)).isTrue();

        JsonNode body = JSON.readTree(Files.readString(dataFile));
        assertThat(body.path("schemaVersion").asText()).isEqualTo("1");
        assertThat(body.path("portfolioId").asLong()).isEqualTo(123L);
        assertThat(body.path("startDate").asText()).isEqualTo("2020-01-01");
        assertThat(body.path("endDate").asText()).isEqualTo("2024-12-31");
        assertThat(body.path("priceMode").asText()).isEqualTo("hl_avg");
        assertThat(body.path("commissionRate").decimalValue().toPlainString()).startsWith("0.00025");
        assertThat(body.path("cash").asText()).isEqualTo("100000.00");
        assertThat(body.path("listedPositions").get(0).path("tsCode").asText()).isEqualTo("600000.SH");
        assertThat(body.path("listedPositions").get(0).path("qty").asInt()).isEqualTo(1000);
        assertThat(body.path("otcPositions").get(0).path("qty").asText()).isEqualTo("1000.00");
        assertThat(body.path("cashFlows").get(0).path("amount").asText()).isEqualTo("5000.00");

        JsonNode meta = JSON.readTree(Files.readString(metaFile));
        assertThat(meta.path("format").asText()).isEqualTo("json");
        assertThat(meta.path("dataFileName").asText()).isEqualTo(BacktestSceneSupport.INITIAL_STATE_FILE);
        assertThat(meta.path("rowCount").asInt()).isEqualTo(1);
        assertThat(meta.path("metadataStatus").asText()).isEqualTo("complete");
        assertThat(meta.path("columns").isArray()).isTrue();
        List<String> columns = new java.util.ArrayList<>();
        meta.path("columns").forEach(node -> columns.add(node.asText()));
        assertThat(columns).containsExactly(
                "schemaVersion", "portfolioId", "startDate", "endDate", "priceMode",
                "commissionRate", "cash", "listedPositions", "otcPositions", "cashFlows");

        ArgumentCaptor<AgentRunDatasetSnapshot> snapshot = ArgumentCaptor.forClass(AgentRunDatasetSnapshot.class);
        verify(datasetRegistry).restore(eq(RUN_ID), snapshot.capture());
        AgentRunDatasetEntry entry = snapshot.getValue().datasets().get(0);
        assertThat(entry.number()).isEqualTo(1);
        assertThat(entry.sortKey()).isEqualTo(BacktestSceneSupport.INITIAL_STATE_FILE);
        assertThat(entry.originalId()).isEqualTo(BacktestSceneSupport.INITIAL_STATE_ORIGINAL_ID);
        assertThat(entry.persistedPath()).isEqualTo(dataFile.toAbsolutePath().normalize().toString());

        verify(runMapper).updateExt(eq(RUN_ID), eq(USER_ID), org.mockito.ArgumentMatchers.anyString());
        JsonNode ext = JSON.readTree(run.getExt());
        assertThat(ext.path(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY).path("sortKey").asText())
                .isEqualTo(BacktestSceneSupport.INITIAL_STATE_FILE);
        assertThat(ext.path(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY).path("normalized").path("cash").asText())
                .isEqualTo("100000.00");
    }

    @Test
    void ensurePreparedRewritesMissingDiskFileFromStoredExt() throws Exception {
        AgentRun run = backtestRun(sampleContext());
        preparer.ensurePrepared(run);
        Path dataFile = tempDir.resolve("ds").resolve("backtest_initial").resolve(RUN_ID)
                .resolve(BacktestSceneSupport.INITIAL_STATE_FILE);
        Files.delete(dataFile);
        assertThat(dataFile).doesNotExist();

        preparer.ensurePrepared(run);

        assertThat(dataFile).exists();
        Path metaFile = tempDir.resolve("ds").resolve("backtest_initial").resolve(RUN_ID)
                .resolve(BacktestSceneSupport.INITIAL_STATE_META_FILE);
        assertThat(metaFile).exists();
        JsonNode body = JSON.readTree(Files.readString(dataFile));
        assertThat(body.path("cash").asText()).isEqualTo("100000.00");
        verify(datasetRegistry, org.mockito.Mockito.times(2)).restore(eq(RUN_ID),
                org.mockito.ArgumentMatchers.any(AgentRunDatasetSnapshot.class));
    }

    @Test
    void ensurePreparedRewritesWhenMetaFileMissingEvenIfJsonExists() throws Exception {
        AgentRun run = backtestRun(sampleContext());
        preparer.ensurePrepared(run);
        Path metaFile = tempDir.resolve("ds").resolve("backtest_initial").resolve(RUN_ID)
                .resolve(BacktestSceneSupport.INITIAL_STATE_META_FILE);
        Files.delete(metaFile);
        assertThat(metaFile).doesNotExist();

        preparer.ensurePrepared(run);

        assertThat(metaFile).exists();
        JsonNode meta = JSON.readTree(Files.readString(metaFile));
        assertThat(meta.path("rowCount").asInt()).isEqualTo(1);
        assertThat(meta.path("metadataStatus").asText()).isEqualTo("complete");
    }

    @Test
    void storedContentIsNotTrimmedWhenRewriting() throws Exception {
        AgentRun run = backtestRun(sampleContext());
        preparer.ensurePrepared(run);
        JsonNode ext = JSON.readTree(run.getExt());
        com.fasterxml.jackson.databind.node.ObjectNode stored =
                (com.fasterxml.jackson.databind.node.ObjectNode) ext.path(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY);
        String padded = "  " + stored.path("content").asText() + "  ";
        stored.put("content", padded);
        run.setExt(JSON.writeValueAsString(ext));
        Path dataFile = tempDir.resolve("ds").resolve("backtest_initial").resolve(RUN_ID)
                .resolve(BacktestSceneSupport.INITIAL_STATE_FILE);
        Files.deleteIfExists(dataFile);

        preparer.ensurePrepared(run);

        assertThat(Files.readString(dataFile)).isEqualTo(padded);
    }

    @Test
    void ensurePreparedSkipsNonBacktestRuns() {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setExt("{\"context_json\":\"{\\\"scenario\\\":\\\"general_research\\\"}\"}");

        preparer.ensurePrepared(run);

        verifyNoInteractions(datasetRegistry);
        verifyNoInteractions(runMapper);
    }

    @Test
    void normalizeDefaultsPriceModeToHlAvg() {
        Map<String, Object> normalized = preparer.normalizeInitialState(Map.of(
                "portfolioId", 1,
                "startDate", "2021-01-01",
                "endDate", "2021-12-31",
                "cash", 1000));
        assertThat(normalized.get("priceMode")).isEqualTo("hl_avg");
        assertThat(normalized.get("cash")).isEqualTo("1000.00");
    }

    private static AgentRun backtestRun(Map<String, Object> context) throws Exception {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("context_json", JSON.writeValueAsString(context));
        run.setExt(JSON.writeValueAsString(ext));
        return run;
    }

    private static Map<String, Object> sampleContext() {
        Map<String, Object> listed = new LinkedHashMap<>();
        listed.put("tsCode", "600000.SH");
        listed.put("qty", 1000);
        Map<String, Object> otc = new LinkedHashMap<>();
        otc.put("tsCode", "000001.OF");
        otc.put("qty", "1000.00");
        Map<String, Object> flow = new LinkedHashMap<>();
        flow.put("date", "2021-06-01");
        flow.put("amount", "5000.00");
        flow.put("note", "加现金");
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("scenario", BacktestSceneSupport.SCENARIO_PORTFOLIO_RULE_BACKTEST);
        context.put("readOnlyBacktest", true);
        context.put("portfolioId", 123);
        context.put("startDate", "2020-01-01");
        context.put("endDate", "2024-12-31");
        context.put("commissionRate", 0.00025);
        context.put("cash", "100000.00");
        context.put("listedPositions", List.of(listed));
        context.put("otcPositions", List.of(otc));
        context.put("cashFlows", List.of(flow));
        return context;
    }
}
