package world.willfrog.agent.platform.backtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import world.willfrog.agent.platform.artifact.AgentRunArtifact;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunArtifactMapper;
import world.willfrog.agent.platform.storage.AgentStoragePaths;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BacktestLedgerArtifactValidatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RUN_ID = "run-validate";
    private static final String DATASET1_SHA = "a".repeat(64);

    @TempDir
    Path tempDir;

    private AgentRunArtifactMapper artifactMapper;
    private BacktestLedgerArtifactValidator validator;
    private Path artifactRoot;

    @BeforeEach
    void setUp() {
        artifactMapper = mock(AgentRunArtifactMapper.class);
        artifactRoot = tempDir.resolve("artifacts");
        AgentStoragePaths storagePaths = new AgentStoragePaths(
                tempDir.resolve("ws").toString(),
                artifactRoot.toString(),
                tempDir.resolve("ds").toString(),
                tempDir.resolve("debug.log").toString());
        validator = new BacktestLedgerArtifactValidator(JSON, artifactMapper, storagePaths);
    }

    @Test
    void matchingDigestAndTotalsProduceStructuredAnswer() throws Exception {
        Map<String, Object> digest = summaryDigest(0, "100000.00", "0.00", "0.00", "100000.00", "0.00");
        String integrity = integrity(BacktestSceneSupport.LEDGER_DIGEST_CONSTANT, DATASET1_SHA, digest);
        Map<String, Object> summary = new LinkedHashMap<>(digest);
        summary.put("schemaVersion", "1");
        summary.put("startDate", "2020-01-01");
        summary.put("endDate", "2024-12-31");
        summary.put("initialAssetValue", "100000.00");
        summary.put("returnRate", "0");
        summary.put("maxDrawdown", "0.00");
        summary.put("exportComplete", true);
        summary.put("integritySha256", integrity);
        Map<String, Object> trades = Map.of("schemaVersion", "1", "trades", List.of());

        AgentRunArtifact summaryRow = writeArtifact("t1", BacktestSceneSupport.SUMMARY_FILE, summary);
        AgentRunArtifact tradesRow = writeArtifact("t1", BacktestSceneSupport.TRADES_FILE, trades);
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(summaryRow, tradesRow));

        BacktestLedgerArtifactValidator.BacktestValidationResult result = validator.validate(runWithInitial());

        assertThat(result.complete()).isTrue();
        assertThat(result.structuredAnswer().get("rejectedLotSize")).isEqualTo(false);
        assertThat(result.structuredAnswer().get("endingTotalValue")).isEqualTo(100000.0);
        assertThat(result.structuredAnswer().get("tradeCount")).isEqualTo(0);
        assertThat(result.structuredAnswer().get("summaryArtifactId")).isEqualTo(summaryRow.getArtifactId());
        assertThat(result.structuredAnswer().get("tradesArtifactId")).isEqualTo(tradesRow.getArtifactId());
        assertThat(result.structuredAnswer().get("rejectionArtifactId")).isNull();
    }

    @Test
    void missingArtifactsAreNotComplete() {
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of());

        BacktestLedgerArtifactValidator.BacktestValidationResult result = validator.validate(runWithInitial());

        assertThat(result.complete()).isFalse();
        assertThat(result.structuredAnswer()).isNull();
    }

    @Test
    void lotSizeRejectionFillsFixedMessageAndNullNumericFields() throws Exception {
        Map<String, Object> digest = new TreeMap<>();
        digest.put("message", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        digest.put("status", BacktestSceneSupport.REJECT_STATUS);
        digest.put("violationCount", 1);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", BacktestSceneSupport.REJECT_STATUS);
        body.put("message", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        body.put("detail", "买入数量 55 不是 100 股整数倍: 600000.SH");
        body.put("violationCount", 1);
        body.put("integritySha256", integrity(BacktestSceneSupport.REJECT_DIGEST_CONSTANT, DATASET1_SHA, digest));
        AgentRunArtifact rejection = writeArtifact("t2", BacktestSceneSupport.REJECTION_FILE, body);
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(rejection));

        BacktestLedgerArtifactValidator.BacktestValidationResult result = validator.validate(runWithInitial());

        assertThat(result.complete()).isTrue();
        assertThat(result.structuredAnswer().get("rejectedLotSize")).isEqualTo(true);
        assertThat(result.structuredAnswer().get("rejectionMessage"))
                .isEqualTo(BacktestSceneSupport.LOT_REJECT_MESSAGE);
        assertThat(result.structuredAnswer().get("rejectionDetail"))
                .isEqualTo("买入数量 55 不是 100 股整数倍: 600000.SH");
        assertThat(result.structuredAnswer().get("rejectionArtifactId")).isEqualTo(rejection.getArtifactId());
        assertThat(result.structuredAnswer().get("endingTotalValue")).isNull();
        assertThat(result.structuredAnswer().get("tradeCount")).isNull();
        assertThat(result.structuredAnswer().get("summaryArtifactId")).isNull();
        assertThat(result.structuredAnswer().get("tradesArtifactId")).isNull();
    }

    @Test
    void tradeCountMismatchIsNotComplete() throws Exception {
        Map<String, Object> digest = summaryDigest(1, "100000.00", "0.00", "0.00", "100000.00", "0.00");
        String integrity = integrity(BacktestSceneSupport.LEDGER_DIGEST_CONSTANT, DATASET1_SHA, digest);
        Map<String, Object> summary = new LinkedHashMap<>(digest);
        summary.put("startDate", "2020-01-01");
        summary.put("endDate", "2024-12-31");
        summary.put("integritySha256", integrity);
        Map<String, Object> trades = Map.of("schemaVersion", "1", "trades", List.of());
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(
                writeArtifact("t3", BacktestSceneSupport.SUMMARY_FILE, summary),
                writeArtifact("t3", BacktestSceneSupport.TRADES_FILE, trades)));

        assertThat(validator.validate(runWithInitial()).complete()).isFalse();
    }

    private AgentRunArtifact writeArtifact(String taskId, String filename, Object body) throws Exception {
        Path file = artifactRoot.resolve(RUN_ID).resolve(taskId).resolve(filename);
        Files.createDirectories(file.getParent());
        Files.writeString(file, JSON.writeValueAsString(body), StandardCharsets.UTF_8);
        return AgentRunArtifact.builder()
                .artifactId(AgentRunArtifact.stableArtifactId(RUN_ID, taskId, filename))
                .runId(RUN_ID)
                .taskId(taskId)
                .filename(filename)
                .relativePath(artifactRoot.relativize(file).toString().replace('\\', '/'))
                .build();
    }

    private AgentRun runWithInitial() {
        try {
            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("startDate", "2020-01-01");
            normalized.put("endDate", "2024-12-31");
            normalized.put("commissionRate", 0.000250);
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("sha256", DATASET1_SHA);
            stored.put("normalized", normalized);
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY, stored);
            AgentRun run = new AgentRun();
            run.setId(RUN_ID);
            run.setExt(JSON.writeValueAsString(ext));
            return run;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Map<String, Object> summaryDigest(int tradeCount,
                                                     String endingCash,
                                                     String listed,
                                                     String otc,
                                                     String endingTotal,
                                                     String totalCommission) {
        Map<String, Object> digest = new TreeMap<>();
        digest.put("commissionRate", "0.000250");
        digest.put("dataset1Sha256", DATASET1_SHA);
        digest.put("endingCash", endingCash);
        digest.put("endingTotalValue", endingTotal);
        digest.put("listedMarketValue", listed);
        digest.put("otcMarketValue", otc);
        digest.put("totalCommission", totalCommission);
        digest.put("tradeCount", tradeCount);
        return digest;
    }

    private static String integrity(String constant, String dataset1Sha256, Map<String, Object> digest)
            throws Exception {
        String canonical = JSON.writeValueAsString(digest);
        byte[] bytes = (constant + dataset1Sha256 + canonical).getBytes(StandardCharsets.UTF_8);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
