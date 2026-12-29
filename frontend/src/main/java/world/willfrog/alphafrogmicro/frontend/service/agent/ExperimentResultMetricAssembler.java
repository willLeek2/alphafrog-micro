package world.willfrog.alphafrogmicro.frontend.service.agent;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMetricsItem;
import world.willfrog.alphafrogmicro.agent.idl.BatchGetRunMetricsRequest;
import world.willfrog.alphafrogmicro.agent.idl.BatchGetRunMetricsResponse;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCostRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunRequest;

/**
 * 读取各根运行的状态、时间与费用。
 * 单根入口走 getRun 与 getRunCost；批量入口一次调用 BatchGetRunMetrics。
 * 评分缺失时表示未评分，耗时与费用缺失时保持空值。
 */
@Service
public class ExperimentResultMetricAssembler {
    public static final String UNRATED = "未评分";

    @DubboReference(group = "langchain", check = false)
    private AgentDubboService runs;

    private final AgentAuthSupport authSupport;

    public ExperimentResultMetricAssembler(AgentAuthSupport authSupport) {
        this.authSupport = authSupport;
    }

    public RootRunMetrics loadByRoot(Authentication authentication, String rootRunId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (caller.userId() == null) {
            return RootRunMetrics.unsigned();
        }
        if (rootRunId == null || rootRunId.isBlank()) {
            return RootRunMetrics.unavailable();
        }
        return readOne(caller, rootRunId);
    }

    /**
     * 使用已经解析的登录上下文，按根运行编号去重后一次批量读取。空白编号不进入结果。
     * 同一个编号只保留第一次出现的位置，并且只向智能体服务请求一次。
     */
    public Map<String, RootRunMetrics> loadByRoots(AgentAuthSupport.AgentAuthContext caller, List<String> rootRunIds) {
        Map<String, RootRunMetrics> metrics = new LinkedHashMap<>();
        if (rootRunIds == null) {
            return metrics;
        }
        boolean signedIn = caller != null && caller.userId() != null;
        for (String rootRunId : rootRunIds) {
            if (rootRunId == null || rootRunId.isBlank() || metrics.containsKey(rootRunId)) {
                continue;
            }
            metrics.put(rootRunId, signedIn ? RootRunMetrics.unavailable() : RootRunMetrics.unsigned());
        }
        if (!signedIn || metrics.isEmpty()) {
            return metrics;
        }
        try {
            BatchGetRunMetricsResponse response = runs.batchGetRunMetrics(BatchGetRunMetricsRequest.newBuilder()
                    .setUserId(caller.userId())
                    .addAllIds(metrics.keySet())
                    .setIsAdmin(caller.admin())
                    .build());
            Map<String, AgentRunMetricsItem> byId = new LinkedHashMap<>();
            for (AgentRunMetricsItem item : response.getItemsList()) {
                if (item.getId() != null && !item.getId().isBlank()) {
                    byId.putIfAbsent(item.getId(), item);
                }
            }
            for (String rootRunId : metrics.keySet()) {
                metrics.put(rootRunId, toMetrics(byId.get(rootRunId)));
            }
        } catch (RpcException failure) {
            return metrics;
        }
        return metrics;
    }

    private RootRunMetrics toMetrics(AgentRunMetricsItem item) {
        if (item == null || !item.getFound()) {
            return RootRunMetrics.unavailable();
        }
        Double cost = item.getHasTotalCost() ? item.getTotalCost() : null;
        String startedAt = blankToNull(item.getStartedAt());
        String completedAt = blankToNull(item.getCompletedAt());
        String scoreLabel = blankToNull(item.getScoreLabel());
        // 模型调用轮数为 0 表示没有计费数据：新增的费用与失败计数字段保持 null，不写成 0。
        boolean hasTurnMetrics = item.getTurns() > 0;
        boolean hasJudgeScore = item.getHasJudgeScore();
        return new RootRunMetrics(blankToNull(item.getStatus()), startedAt, completedAt,
                durationMillis(startedAt, completedAt), cost, scoreLabel == null ? UNRATED : scoreLabel, true,
                hasTurnMetrics ? item.getInputTokens() : null,
                hasTurnMetrics ? item.getOutputTokens() : null,
                hasTurnMetrics ? item.getCachedTokens() : null,
                hasTurnMetrics ? item.getCostAmount() : null,
                hasTurnMetrics ? item.getProviderActualCost() : null,
                hasTurnMetrics ? item.getProviderCacheDiscount() : null,
                hasTurnMetrics ? item.getAbnormalBillingCount() : null,
                hasTurnMetrics ? item.getHasAbnormalBilling() : null,
                hasTurnMetrics ? item.getTurns() : null,
                hasTurnMetrics ? item.getCallFailureCount() : null,
                hasTurnMetrics ? item.getLlmCallFailureCount() : null,
                hasTurnMetrics ? item.getToolCallFailureCount() : null,
                hasJudgeScore ? item.getJudgeScore() : null,
                hasJudgeScore ? item.getJudgeMaxScore() : null);
    }

    /**
     * 单个根运行与批量路径共用同一份批量读取结果，避免单根与批量两套口径。
     * 未登录返回 unsigned()、空白编号返回 unavailable()，这两种情况在进入批量路径前直接短路。
     */
    private RootRunMetrics readOne(AgentAuthSupport.AgentAuthContext caller, String rootRunId) {
        if (caller == null || caller.userId() == null) {
            return RootRunMetrics.unsigned();
        }
        if (rootRunId == null || rootRunId.isBlank()) {
            return RootRunMetrics.unavailable();
        }
        RootRunMetrics loaded = loadByRoots(caller, List.of(rootRunId)).get(rootRunId);
        return loaded == null ? RootRunMetrics.unavailable() : loaded;
    }

    private static Long durationMillis(String startedAt, String completedAt) {
        if (startedAt == null || completedAt == null) {
            return null;
        }
        try {
            long millis = Instant.parse(completedAt).toEpochMilli() - Instant.parse(startedAt).toEpochMilli();
            return millis < 0 ? null : millis;
        } catch (DateTimeParseException failure) {
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public record RootRunMetrics(String status, String startedAt, String completedAt, Long durationMillis,
            Double totalCost, String scoreLabel, boolean signedIn,
            Long inputTokens, Long outputTokens, Long cachedTokens,
            Double costAmount, Double providerActualCost, Double providerCacheDiscount,
            Integer abnormalBillingCount, Boolean hasAbnormalBilling,
            Integer turns, Integer callFailureCount, Integer llmCallFailureCount, Integer toolCallFailureCount,
            Double judgeScore, Double judgeMaxScore) {
        public static RootRunMetrics unsigned() {
            return new RootRunMetrics(null, null, null, null, null, UNRATED, false,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null);
        }

        public static RootRunMetrics unavailable() {
            return new RootRunMetrics(null, null, null, null, null, UNRATED, true,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null);
        }
    }
}
