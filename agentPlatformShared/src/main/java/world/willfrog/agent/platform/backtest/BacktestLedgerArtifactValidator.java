package world.willfrog.agent.platform.backtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.artifact.AgentRunArtifact;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunArtifactMapper;
import world.willfrog.agent.platform.storage.AgentStoragePaths;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Java 侧独立复核回测产物：结合 {@code AgentRun.ext.backtest_initial_dataset} 冻结的期初参数，
 * 核验两个结果文件或合法手数违规回执，并组装前端用的结构化摘要。
 *
 * <p>防跳过辅助库校验摘要按 UTF-8 字节计算 {@code sha256}，十六进制小写；不是密码学意义上的
 * 不可伪造签名。同一运行多次重试产生同名文件时，按产生时间取最新一组。</p>
 */
@Component
@Slf4j
public class BacktestLedgerArtifactValidator {

    public static final BigDecimal VALUE_TOLERANCE = new BigDecimal("0.01");
    public static final BigDecimal RATE_TOLERANCE = new BigDecimal("0.000001");
    public static final int MAX_TAIL_REPAIR_ATTEMPTS = 3;

    private final ObjectMapper objectMapper;
    private final AgentRunArtifactMapper artifactMapper;
    private final AgentStoragePaths storagePaths;

    public BacktestLedgerArtifactValidator(ObjectMapper objectMapper,
                                           AgentRunArtifactMapper artifactMapper,
                                           AgentStoragePaths storagePaths) {
        this.objectMapper = objectMapper;
        this.artifactMapper = artifactMapper;
        this.storagePaths = storagePaths;
    }

    public BacktestValidationResult validate(AgentRun run) {
        if (run == null || run.getId() == null || run.getId().isBlank()) {
            return BacktestValidationResult.incomplete();
        }
        JsonNode initial = initialDatasetNode(run);
        if (initial == null) {
            return BacktestValidationResult.incomplete();
        }
        String dataset1Sha256 = initial.path("sha256").asText("");
        if (dataset1Sha256.isBlank()) {
            return BacktestValidationResult.incomplete();
        }
        List<AgentRunArtifact> artifacts = artifactMapper == null
                ? List.of()
                : artifactMapper.listByRunId(run.getId());
        for (List<AgentRunArtifact> group : groupsByTaskNewestFirst(artifacts)) {
            BacktestValidationResult result = validateGroup(group, initial, dataset1Sha256);
            if (result.complete()) {
                return result;
            }
        }
        return BacktestValidationResult.incomplete();
    }

    private BacktestValidationResult validateGroup(List<AgentRunArtifact> group,
                                                   JsonNode initial,
                                                   String dataset1Sha256) {
        AgentRunArtifact rejection = named(group, BacktestSceneSupport.REJECTION_FILE);
        if (rejection != null) {
            return validateRejection(rejection, initial, dataset1Sha256);
        }
        AgentRunArtifact summary = named(group, BacktestSceneSupport.SUMMARY_FILE);
        AgentRunArtifact trades = named(group, BacktestSceneSupport.TRADES_FILE);
        if (summary == null || trades == null) {
            return BacktestValidationResult.incomplete();
        }
        return validateSummaryAndTrades(summary, trades, initial, dataset1Sha256);
    }

    private BacktestValidationResult validateRejection(AgentRunArtifact rejection,
                                                       JsonNode initial,
                                                       String dataset1Sha256) {
        JsonNode body = readArtifactJson(rejection);
        if (body == null) {
            return BacktestValidationResult.incomplete();
        }
        if (!BacktestSceneSupport.REJECT_STATUS.equals(body.path("status").asText())) {
            return BacktestValidationResult.incomplete();
        }
        int violationCount = positiveInt(body.path("violationCount"));
        if (violationCount < 1) {
            return BacktestValidationResult.incomplete();
        }
        Map<String, Object> digest = new TreeMap<>();
        digest.put("message", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        digest.put("status", BacktestSceneSupport.REJECT_STATUS);
        digest.put("violationCount", violationCount);
        if (!matchesIntegrity(BacktestSceneSupport.REJECT_DIGEST_CONSTANT, dataset1Sha256,
                digest, body.path("integritySha256").asText())) {
            return BacktestValidationResult.incomplete();
        }
        Map<String, Object> answer = rejectedAnswer(body, rejection.getArtifactId());
        copyNullNumericFields(answer);
        answer.put("startDate", text(initial.path("normalized"), "startDate"));
        answer.put("endDate", text(initial.path("normalized"), "endDate"));
        answer.put("commissionRate", null);
        answer.put("exportComplete", null);
        answer.put("summaryArtifactId", null);
        answer.put("tradesArtifactId", null);
        return BacktestValidationResult.ok(answer);
    }

    private BacktestValidationResult validateSummaryAndTrades(AgentRunArtifact summaryArtifact,
                                                              AgentRunArtifact tradesArtifact,
                                                              JsonNode initial,
                                                              String dataset1Sha256) {
        JsonNode summary = readArtifactJson(summaryArtifact);
        JsonNode tradesDoc = readArtifactJson(tradesArtifact);
        if (summary == null || tradesDoc == null) {
            return BacktestValidationResult.incomplete();
        }
        JsonNode normalized = initial.path("normalized");
        String expectedStart = text(normalized, "startDate");
        String expectedEnd = text(normalized, "endDate");
        BigDecimal expectedRate = decimal(normalized.path("commissionRate"));
        if (!expectedStart.equals(summary.path("startDate").asText())
                || !expectedEnd.equals(summary.path("endDate").asText())
                || expectedRate.subtract(decimal(summary.path("commissionRate"))).abs()
                .compareTo(RATE_TOLERANCE) > 0) {
            return BacktestValidationResult.incomplete();
        }
        if (!summary.path("exportComplete").asBoolean(false)
                || !isPresentNumber(summary.path("initialAssetValue"))
                || !isPresentNumber(summary.path("returnRate"))
                || !isPresentNumber(summary.path("maxDrawdown"))) {
            return BacktestValidationResult.incomplete();
        }
        JsonNode trades = tradesDoc.path("trades");
        if (!trades.isArray()) {
            return BacktestValidationResult.incomplete();
        }
        int tradeCount = trades.size();
        if (summary.path("tradeCount").asInt(-1) != tradeCount) {
            return BacktestValidationResult.incomplete();
        }
        BigDecimal commissionSum = BigDecimal.ZERO;
        for (JsonNode trade : trades) {
            commissionSum = commissionSum.add(decimal(trade.path("commission")));
        }
        BigDecimal totalCommission = decimal(summary.path("totalCommission"));
        if (commissionSum.subtract(totalCommission).abs().compareTo(VALUE_TOLERANCE) > 0) {
            return BacktestValidationResult.incomplete();
        }
        BigDecimal endingCash = decimal(summary.path("endingCash"));
        BigDecimal listed = decimal(summary.path("listedMarketValue"));
        BigDecimal otc = decimal(summary.path("otcMarketValue"));
        BigDecimal endingTotal = decimal(summary.path("endingTotalValue"));
        if (endingCash.add(listed).add(otc).subtract(endingTotal).abs().compareTo(VALUE_TOLERANCE) > 0) {
            return BacktestValidationResult.incomplete();
        }
        Map<String, Object> digest = new TreeMap<>();
        digest.put("commissionRate", rateString(decimal(summary.path("commissionRate"))));
        digest.put("dataset1Sha256", dataset1Sha256);
        digest.put("endingCash", moneyString(endingCash));
        digest.put("endingTotalValue", moneyString(endingTotal));
        digest.put("listedMarketValue", moneyString(listed));
        digest.put("otcMarketValue", moneyString(otc));
        digest.put("totalCommission", moneyString(totalCommission));
        digest.put("tradeCount", tradeCount);
        if (!matchesIntegrity(BacktestSceneSupport.LEDGER_DIGEST_CONSTANT, dataset1Sha256,
                digest, summary.path("integritySha256").asText())) {
            return BacktestValidationResult.incomplete();
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("rejectedLotSize", false);
        answer.put("rejectionMessage", null);
        answer.put("rejectionDetail", null);
        answer.put("rejectionArtifactId", null);
        answer.put("startDate", expectedStart);
        answer.put("endDate", expectedEnd);
        answer.put("initialAssetValue", numberOrNull(summary.path("initialAssetValue")));
        answer.put("endingCash", endingCash.doubleValue());
        answer.put("listedMarketValue", listed.doubleValue());
        answer.put("otcMarketValue", otc.doubleValue());
        answer.put("endingTotalValue", endingTotal.doubleValue());
        answer.put("returnRate", numberOrNull(summary.path("returnRate")));
        answer.put("maxDrawdown", numberOrNull(summary.path("maxDrawdown")));
        answer.put("tradeCount", tradeCount);
        answer.put("totalCommission", totalCommission.doubleValue());
        answer.put("commissionRate", expectedRate.doubleValue());
        answer.put("exportComplete", summary.path("exportComplete").asBoolean(false));
        answer.put("summaryArtifactId", summaryArtifact.getArtifactId());
        answer.put("tradesArtifactId", tradesArtifact.getArtifactId());
        return BacktestValidationResult.ok(answer);
    }

    private Map<String, Object> rejectedAnswer(JsonNode body, String rejectionArtifactId) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("rejectedLotSize", true);
        answer.put("rejectionMessage", BacktestSceneSupport.LOT_REJECT_MESSAGE);
        answer.put("rejectionDetail", body.path("detail").asText(""));
        answer.put("rejectionArtifactId", rejectionArtifactId);
        return answer;
    }

    private static void copyNullNumericFields(Map<String, Object> answer) {
        answer.put("initialAssetValue", null);
        answer.put("endingCash", null);
        answer.put("listedMarketValue", null);
        answer.put("otcMarketValue", null);
        answer.put("endingTotalValue", null);
        answer.put("returnRate", null);
        answer.put("maxDrawdown", null);
        answer.put("tradeCount", null);
        answer.put("totalCommission", null);
    }

    private JsonNode initialDatasetNode(AgentRun run) {
        JsonNode ext = BacktestSceneSupport.parseObject(run.getExt(), objectMapper);
        if (ext == null) {
            return null;
        }
        JsonNode stored = ext.get(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY);
        return stored != null && stored.isObject() ? stored : null;
    }

    private JsonNode readArtifactJson(AgentRunArtifact artifact) {
        if (artifact == null || artifact.getRelativePath() == null || artifact.getRelativePath().isBlank()) {
            return null;
        }
        Path root = storagePaths.artifactRoot().toAbsolutePath().normalize();
        Path file = root.resolve(artifact.getRelativePath()).normalize();
        try {
            if (!file.startsWith(root)) {
                return null;
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            return objectMapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception failure) {
            log.warn("读取回测产物失败: artifactId={} path={} err={}",
                    artifact.getArtifactId(), file, failure.getMessage());
            return null;
        }
    }

    private static List<List<AgentRunArtifact>> groupsByTaskNewestFirst(List<AgentRunArtifact> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) {
            return List.of();
        }
        Map<String, List<AgentRunArtifact>> grouped = new LinkedHashMap<>();
        for (AgentRunArtifact artifact : artifacts) {
            if (artifact == null) {
                continue;
            }
            String taskId = artifact.getTaskId() == null || artifact.getTaskId().isBlank()
                    ? ""
                    : artifact.getTaskId();
            grouped.computeIfAbsent(taskId, ignored -> new ArrayList<>()).add(artifact);
        }
        List<List<AgentRunArtifact>> groups = new ArrayList<>(grouped.values());
        groups.sort(Comparator.comparing(BacktestLedgerArtifactValidator::groupRank,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return groups;
    }

    private static GroupRank groupRank(List<AgentRunArtifact> group) {
        OffsetDateTime producedAt = null;
        Long id = null;
        for (AgentRunArtifact artifact : group) {
            if (artifact.getProducedAt() != null
                    && (producedAt == null || artifact.getProducedAt().isAfter(producedAt))) {
                producedAt = artifact.getProducedAt();
            }
            if (artifact.getId() != null && (id == null || artifact.getId() > id)) {
                id = artifact.getId();
            }
        }
        return new GroupRank(producedAt, id);
    }

    private record GroupRank(OffsetDateTime producedAt, Long id) implements Comparable<GroupRank> {
        @Override
        public int compareTo(GroupRank other) {
            int byTime = Comparator.nullsLast(OffsetDateTime::compareTo)
                    .compare(producedAt, other.producedAt);
            if (byTime != 0) {
                return byTime;
            }
            return Comparator.nullsLast(Long::compareTo).compare(id, other.id);
        }
    }

    private static AgentRunArtifact named(List<AgentRunArtifact> artifacts, String filename) {
        if (artifacts == null || artifacts.isEmpty()) {
            return null;
        }
        for (AgentRunArtifact artifact : artifacts) {
            if (filename.equals(artifact.getFilename())) {
                return artifact;
            }
        }
        return null;
    }

    private boolean matchesIntegrity(String constant,
                                     String dataset1Sha256,
                                     Map<String, Object> digest,
                                     String actual) {
        if (actual == null || actual.isBlank()) {
            return false;
        }
        String canonical;
        try {
            canonical = objectMapper.writeValueAsString(digest);
        } catch (Exception failure) {
            return false;
        }
        String expected = sha256Hex((constant + dataset1Sha256 + canonical).getBytes(StandardCharsets.UTF_8));
        return expected.equalsIgnoreCase(actual);
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText("");
    }

    static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || node.asText("").isBlank()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(node.asText());
        } catch (NumberFormatException ignored) {
            return BigDecimal.ZERO;
        }
    }

    static String moneyString(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String rateString(BigDecimal value) {
        return value.setScale(6, RoundingMode.HALF_UP).toPlainString();
    }

    private static Object numberOrNull(JsonNode node) {
        if (!isPresentNumber(node)) {
            return null;
        }
        try {
            return new BigDecimal(node.asText()).doubleValue();
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean isPresentNumber(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return false;
        }
        if (node.isNumber()) {
            return true;
        }
        String text = node.asText("");
        if (text.isBlank()) {
            return false;
        }
        try {
            new BigDecimal(text);
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static int positiveInt(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return -1;
        }
        if (node.isInt() || node.isLong() || node.isIntegralNumber()) {
            return node.asInt(-1);
        }
        String text = node.asText("");
        if (text.isBlank()) {
            return -1;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /**
     * 校验结果：{@code complete} 为真时 {@code structuredAnswer} 可写入运行快照。
     */
    public record BacktestValidationResult(boolean complete, Map<String, Object> structuredAnswer) {
        public static BacktestValidationResult incomplete() {
            return new BacktestValidationResult(false, null);
        }

        public static BacktestValidationResult ok(Map<String, Object> structuredAnswer) {
            return new BacktestValidationResult(true, structuredAnswer);
        }
    }
}
