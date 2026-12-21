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
        return new RootRunMetrics(blankToNull(item.getStatus()), startedAt, completedAt,
                durationMillis(startedAt, completedAt), cost, UNRATED, true);
    }

    private RootRunMetrics readOne(AgentAuthSupport.AgentAuthContext caller, String rootRunId) {
        AgentRunMessage run;
        try {
            run = runs.getRun(GetAgentRunRequest.newBuilder()
                    .setUserId(caller.userId())
                    .setId(rootRunId)
                    .setIsAdmin(caller.admin())
                    .build());
        } catch (RpcException failure) {
            return RootRunMetrics.unavailable();
        }
        Double cost = null;
        try {
            AgentRunCostMessage loaded = runs.getRunCost(GetAgentRunCostRequest.newBuilder()
                    .setUserId(caller.userId())
                    .setId(rootRunId)
                    .setIsAdmin(caller.admin())
                    .build());
            if (loaded.getHasTotalCost()) {
                cost = loaded.getTotalCost();
            }
        } catch (RpcException failure) {
            cost = null;
        }
        String startedAt = blankToNull(run.getStartedAt());
        String completedAt = blankToNull(run.getCompletedAt());
        return new RootRunMetrics(blankToNull(run.getStatus()), startedAt, completedAt,
                durationMillis(startedAt, completedAt), cost, UNRATED, true);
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
            Double totalCost, String scoreLabel, boolean signedIn) {
        public static RootRunMetrics unsigned() {
            return new RootRunMetrics(null, null, null, null, null, UNRATED, false);
        }

        public static RootRunMetrics unavailable() {
            return new RootRunMetrics(null, null, null, null, null, UNRATED, true);
        }
    }
}
