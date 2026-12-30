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

    @Test
    void newerPassingSummaryGroupBeatsOlderRejection() throws Exception {
        Map<String, Object> oldDigest = new TreeMap<>();
        oldDigest.put("message", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        oldDigest.put("status", BacktestSceneSupport.REJECT_STATUS);
        oldDigest.put("violationCount", 1);
        Map<String, Object> oldBody = new LinkedHashMap<>();
        oldBody.put("status", BacktestSceneSupport.REJECT_STATUS);
        oldBody.put("message", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        oldBody.put("detail", "旧回执");
        oldBody.put("violationCount", 1);
        oldBody.put("integritySha256", integrity(BacktestSceneSupport.REJECT_DIGEST_CONSTANT, DATASET1_SHA, oldDigest));
        AgentRunArtifact oldRejection = writeArtifact("old-task", BacktestSceneSupport.REJECTION_FILE, oldBody,
                java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z"), 1L);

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
        AgentRunArtifact summaryRow = writeArtifact("new-task", BacktestSceneSupport.SUMMARY_FILE, summary,
                java.time.OffsetDateTime.parse("2026-02-01T00:00:00Z"), 20L);
        AgentRunArtifact tradesRow = writeArtifact("new-task", BacktestSceneSupport.TRADES_FILE,
                Map.of("schemaVersion", "1", "trades", List.of()),
                java.time.OffsetDateTime.parse("2026-02-01T00:00:00Z"), 21L);
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(oldRejection, summaryRow, tradesRow));

        BacktestLedgerArtifactValidator.BacktestValidationResult result = validator.validate(runWithInitial());

        assertThat(result.complete()).isTrue();
        assertThat(result.structuredAnswer().get("rejectedLotSize")).isEqualTo(false);
        assertThat(result.structuredAnswer().get("summaryArtifactId")).isEqualTo(summaryRow.getArtifactId());
    }

    @Test
    void violationCountIsReadFromReceiptNotHardcoded() throws Exception {
        Map<String, Object> digest = new TreeMap<>();
        digest.put("message", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        digest.put("status", BacktestSceneSupport.REJECT_STATUS);
        digest.put("violationCount", 2);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", BacktestSceneSupport.REJECT_STATUS);
        body.put("message", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        body.put("detail", "两处手数违规");
        body.put("violationCount", 2);
        body.put("integritySha256", integrity(BacktestSceneSupport.REJECT_DIGEST_CONSTANT, DATASET1_SHA, digest));
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(
                writeArtifact("t-count", BacktestSceneSupport.REJECTION_FILE, body)));

        assertThat(validator.validate(runWithInitial()).complete()).isTrue();
    }

    @Test
    void commissionRateToleranceIsOneMillionth() throws Exception {
        Map<String, Object> digest = summaryDigest(0, "100000.00", "0.00", "0.00", "100000.00", "0.00");
        digest.put("commissionRate", "0.000260");
        String integrity = integrity(BacktestSceneSupport.LEDGER_DIGEST_CONSTANT, DATASET1_SHA, digest);
        Map<String, Object> summary = new LinkedHashMap<>(digest);
        summary.put("startDate", "2020-01-01");
        summary.put("endDate", "2024-12-31");
        summary.put("initialAssetValue", "100000.00");
        summary.put("returnRate", "0");
        summary.put("maxDrawdown", "0.00");
        summary.put("exportComplete", true);
        summary.put("integritySha256", integrity);
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(
                writeArtifact("t-rate", BacktestSceneSupport.SUMMARY_FILE, summary),
                writeArtifact("t-rate", BacktestSceneSupport.TRADES_FILE, Map.of("schemaVersion", "1", "trades", List.of()))));

        assertThat(validator.validate(runWithInitial()).complete()).isFalse();
    }

    @Test
    void exportCompleteFalseIsNotComplete() throws Exception {
        Map<String, Object> digest = summaryDigest(0, "100000.00", "0.00", "0.00", "100000.00", "0.00");
        String integrity = integrity(BacktestSceneSupport.LEDGER_DIGEST_CONSTANT, DATASET1_SHA, digest);
        Map<String, Object> summary = new LinkedHashMap<>(digest);
        summary.put("startDate", "2020-01-01");
        summary.put("endDate", "2024-12-31");
        summary.put("initialAssetValue", "100000.00");
        summary.put("returnRate", "0");
        summary.put("maxDrawdown", "0.00");
        summary.put("exportComplete", false);
        summary.put("integritySha256", integrity);
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(
                writeArtifact("t-export", BacktestSceneSupport.SUMMARY_FILE, summary),
                writeArtifact("t-export", BacktestSceneSupport.TRADES_FILE, Map.of("schemaVersion", "1", "trades", List.of()))));

        assertThat(validator.validate(runWithInitial()).complete()).isFalse();
    }

    @Test
    void pathOutsideArtifactRootIsNotRead() throws Exception {
        Path outside = tempDir.resolve("outside.json");
        Files.writeString(outside, "{\"status\":\"REJECTED_LOT_SIZE_RULE\"}", StandardCharsets.UTF_8);
        AgentRunArtifact escaped = AgentRunArtifact.builder()
                .artifactId("escaped")
                .runId(RUN_ID)
                .taskId("t-escape")
                .filename(BacktestSceneSupport.REJECTION_FILE)
                .relativePath("../outside.json")
                .producedAt(java.time.OffsetDateTime.parse("2026-03-01T00:00:00Z"))
                .id(99L)
                .build();
        when(artifactMapper.listByRunId(RUN_ID)).thenReturn(List.of(escaped));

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
                .producedAt(java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z"))
                .id(1L)
                .build();
    }

    private AgentRunArtifact writeArtifact(String taskId, String filename, Object body,
                                           java.time.OffsetDateTime producedAt, long id) throws Exception {
        AgentRunArtifact artifact = writeArtifact(taskId, filename, body);
        artifact.setProducedAt(producedAt);
        artifact.setId(id);
        return artifact;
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
