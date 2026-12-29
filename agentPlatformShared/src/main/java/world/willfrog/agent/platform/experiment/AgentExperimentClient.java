package world.willfrog.agent.platform.experiment;

import java.util.List;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.racing.RacingExperimentClient;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ExperimentResultRow;
import world.willfrog.racing.idl.ExperimentUsageReceipt;
import world.willfrog.racing.idl.RecordExperimentUsageRequest;
import world.willfrog.racing.idl.RuntimeCallContext;

/** 工具取值通过持久根绑定建立上下文，子运行沿用原根范围。 */
@Component
public final class AgentExperimentClient {
    private final ExperimentRunContextFactory contexts;
    private final RacingExperimentClient experiments;

    public AgentExperimentClient(ExperimentRunContextFactory contexts, RacingExperimentClient experiments) {
        this.contexts = contexts;
        this.experiments = experiments;
    }

    public EvaluationValue evaluate(String runId, String experimentId,
            String ordinaryDefaultJson, String ordinaryDefaultSourceJson) {
        return experiments.evaluate(contexts.current(runId, "evaluate:" + runId + ":" + experimentId),
                experimentId, ordinaryDefaultJson, ordinaryDefaultSourceJson);
    }

    /** 带指定候选的取值：离线实验指定候选时携带，重试与补偿重评必须继续携带同一个值。 */
    public EvaluationValue evaluate(String runId, String experimentId,
            String ordinaryDefaultJson, String ordinaryDefaultSourceJson, String pinnedCandidateId) {
        return experiments.evaluate(contexts.current(runId, "evaluate:" + runId + ":" + experimentId),
                experimentId, ordinaryDefaultJson, ordinaryDefaultSourceJson, pinnedCandidateId);
    }

    /** 用根运行冻结的身份与指定调用编号构造新的调用上下文（使用上报用）。 */
    public RuntimeCallContext currentFor(String rootRunId, String operationId) {
        return contexts.current(rootRunId, operationId);
    }

    /** 按使用记录编号读取结果反馈行（评委分数）；没有反馈行时返回空列表。 */
    public List<ExperimentResultRow> readFeedback(String usageId) {
        return experiments.readExperimentResultFeedback(usageId);
    }

    /** 调用编号用于关联本次使用记录与工具调用。 */
    public ExperimentUsageReceipt recordUsage(String runId, String toolCallId, RecordExperimentUsageRequest request) {
        return experiments.recordUsage(contexts.current(runId, toolCallId), request);
    }
}
