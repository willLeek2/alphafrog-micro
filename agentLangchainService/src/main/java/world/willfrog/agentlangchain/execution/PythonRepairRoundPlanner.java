package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.asynctask.AsyncToolTask;
import world.willfrog.agent.platform.asynctask.AsyncToolTaskStore;
import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.PythonRepairContext;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.tools.python.PythonSandboxJobRequestAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 从同一次节点尝试的异步任务行派生 Python 修复回合的判定。
 *
 * <p>第一版把修复状态写在运行级锚点里；第二版没有锚点，判定改成每次恢复分段时现算。判定事实全部
 * 来自任务行：结果接收方在失败行的结果载荷顶层固定写下 {@code exit_reason}、{@code retryable} 与
 * {@code repair_pending}，这里只读这些值，不另立状态。</p>
 *
 * <p>判定口径：</p>
 * <ul>
 *   <li>以「最新一条真正派发过的 {@code executePython} 任务行」为准：派发前就被拒绝的行
 *       （请求快照为空）不改变修复回合的状态，只作为工具失败结果交回模型。</li>
 *   <li>这一行是成功、或是缺少沙箱终态事实的失败时，不算修复回合，把结果照常交回模型。</li>
 *   <li>这一行是沙箱真实终态失败：只有「不可重试且结束分类是 {@code NON_ZERO_EXIT}」才算可修复
 *       失败；可修复失败行数就是已发起的修复次数，达到上限 3 次时第三次失败直接判定用尽。</li>
 *   <li>其余真实终态失败按不可修复处理，节点以 {@code external_tool_terminal_failure} 收尾。</li>
 *   <li>失败指纹集合包含所有带请求快照的失败行（含基础设施失败），用于拦住原样重放已失败的代码；
 *       指纹排除操作标识，换工具调用标识重放同一份代码也拦得住。</li>
 * </ul>
 *
 * <p>查询范围是四元组 {@code (run_id, plan_generation, node_id, node_attempt)}：工作项主键按分段
 * 自增，用工作项编号查不到前序分段的失败行，所以必须经等待组关联。</p>
 */
@Component
@Slf4j
public class PythonRepairRoundPlanner {

    /** 修复回合上限：第三次可修复失败不再发起新一轮修复。 */
    static final int MAX_REPAIR_ATTEMPTS = 3;

    /** 一次节点尝试最多读回多少条任务行；正常流程远小于这个数，这里只防异常数据把请求撑大。 */
    private static final int ROW_LIMIT = 64;

    private final AsyncToolTaskStore tasks;
    private final ObjectMapper objectMapper;
    private final AgentPromptService promptService;
    private final PythonSandboxJobRequestAdapter requestAdapter = new PythonSandboxJobRequestAdapter();

    public PythonRepairRoundPlanner(AsyncToolTaskStore tasks,
                                    ObjectMapper objectMapper,
                                    AgentPromptService promptService) {
        this.tasks = tasks;
        this.objectMapper = objectMapper;
        this.promptService = promptService;
    }

    /**
     * 判定这次恢复是否进入修复回合。没有任务存储、或这次节点尝试没有 executePython 任务行时返回空判定。
     *
     * @param identity 当前分段的身份；只用它的运行、计划代际、节点与节点尝试四个字段
     */
    public PythonRepairRound plan(NodeWorkItemIdentity identity) {
        if (tasks == null) {
            return PythonRepairRound.none(null);
        }
        List<AsyncToolTask> rows = tasks.listRecentByNodeAttempt(
                identity.runId(), identity.planGeneration(), identity.nodeId(), identity.nodeAttempt(),
                ToolJobAnchor.EXECUTE_PYTHON_TOOL, ROW_LIMIT);
        if (rows == null || rows.isEmpty()) {
            return PythonRepairRound.none(null);
        }
        Set<String> fingerprints = new LinkedHashSet<>();
        List<AsyncToolTask> repairableRows = new ArrayList<>();
        for (AsyncToolTask row : rows) {
            if (!"FAILED".equals(row.getState())) {
                continue;
            }
            repairFingerprint(row.getRequestJson()).ifPresent(fingerprints::add);
            if (repairable(row)) {
                repairableRows.add(row);
            }
        }
        int attempts = repairableRows.size();
        PythonRepairContext context = fingerprints.isEmpty() && attempts == 0
                ? null : new PythonRepairContext(attempts, List.copyOf(fingerprints));

        AsyncToolTask latestDispatched = null;
        for (AsyncToolTask row : rows) {
            if (dispatched(row)) {
                latestDispatched = row;
                break;
            }
        }
        if (latestDispatched == null) {
            return PythonRepairRound.none(context);
        }
        // 轮次开始：最新一条任务行就是这次真实派发的行；否则这一分段只是修复回合中间的一次
        // 原地拒绝（例如原样重放被拦下），仍属同一轮修复，但不重复追加说明与发事件。
        boolean roundStart = rows.get(0) == latestDispatched;
        if (!"FAILED".equals(latestDispatched.getState()) || !hasSandboxTerminalFacts(latestDispatched)) {
            // 成功行，或缺少沙箱终态事实的派发行：都不是沙箱给出的可修复失败，照常交回模型。
            return PythonRepairRound.none(context);
        }
        // 仍在修复回合的判据与附录口径一致：这一条是带 repair_pending 的可修复失败行。
        if (!repairable(latestDispatched)
                || !WaitMemberResultPayload.repairPending(latestDispatched.getResultRefJson(), objectMapper)) {
            return new PythonRepairRound.TerminalFailure("external_tool_terminal_failure", context);
        }
        if (attempts >= MAX_REPAIR_ATTEMPTS) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("python_repair_exhausted", true);
            metadata.put("max_attempts", MAX_REPAIR_ATTEMPTS);
            metadata.put("failed_request_count", fingerprints.size());
            metadata.put("python_repair_attempt", attempts - 1);
            return new PythonRepairRound.Exhausted("python_repair_exhausted", metadata, context);
        }
        Map<String, Object> eventMetadata = new LinkedHashMap<>();
        eventMetadata.put("python_repair_attempt", attempts);
        eventMetadata.put("failed_request_count", fingerprints.size());
        eventMetadata.put("exit_reason", WaitMemberResultPayload.exitReason(
                latestDispatched.getResultRefJson(), objectMapper));
        return new PythonRepairRound.Repair(attempts, roundStart,
                roundStart ? repairInstruction(latestDispatched, attempts) : null,
                context, eventMetadata);
    }

    /** 这一行是否代表一次真正发给沙箱的派发：派发前被拒绝的行请求快照是空对象。 */
    private static boolean dispatched(AsyncToolTask row) {
        String request = row.getRequestJson();
        if (request == null || request.isBlank()) {
            return false;
        }
        return !"{}".equals(request.trim());
    }

    /**
     * 一条任务行是否算可修复失败：沙箱真实终态、状态失败、明示不可重试、结束分类是用户代码非零退出。
     */
    private boolean repairable(AsyncToolTask row) {
        String result = row.getResultRefJson();
        if (!hasSandboxTerminalFacts(row)) {
            return false;
        }
        return WaitMemberResultPayload.retryableForbidden(result, objectMapper)
                && WaitMemberResultPayload.NON_ZERO_EXIT.equalsIgnoreCase(
                        WaitMemberResultPayload.exitReason(result, objectMapper));
    }

    /** 结果接收方写下的真实沙箱终态行才有结束分类字段；执行器当场写下的失败没有。 */
    private boolean hasSandboxTerminalFacts(AsyncToolTask row) {
        return WaitMemberResultPayload.hasExitReason(row.getResultRefJson(), objectMapper);
    }

    /**
     * 修复说明：阶段说明加失败事实。失败代码从请求快照里的完整创建请求取，取不到时按不可用处理；
     * 结果正文作为标准输出预览，标准错误没有单独保存，按不可用处理。
     */
    private PromptText repairInstruction(AsyncToolTask latest, int attempt) {
        String result = latest.getResultRefJson();
        String stdoutPreview = bounded(WaitMemberResultPayload.output(result, objectMapper));
        String failedCodePreview = failedCodePreview(latest.getRequestJson());
        return PromptText.concat(
                promptService.pythonRepairStageInstructionText(),
                promptService.pythonRepairContextInstructionText(
                        String.valueOf(attempt),
                        "FAILED",
                        unavailable(WaitMemberResultPayload.exitReason(result, objectMapper)),
                        unavailable(WaitMemberResultPayload.errorCode(result, objectMapper)),
                        "false",
                        unavailable(stdoutPreview),
                        "(unavailable)",
                        unavailable(failedCodePreview)));
    }

    /** 从派发证明的完整创建请求里取失败代码的有界预览；证明缺请求快照时返回空。 */
    private String failedCodePreview(String requestJson) {
        Optional<WaitMemberDispatchProof> proof = WaitMemberDispatchProof.fromJson(objectMapper, requestJson);
        if (proof.isEmpty()) {
            return null;
        }
        String createRequestJson = proof.get().createRequestJson();
        if (createRequestJson == null || createRequestJson.isBlank()) {
            return null;
        }
        try {
            return SandboxJobResponses.boundedPreview(requestAdapter.payloadPreview(createRequestJson));
        } catch (RuntimeException malformed) {
            log.warn("修复回合读取失败代码失败，按不可用处理：{}", malformed.getMessage());
            return null;
        }
    }

    /**
     * 从请求快照里的 canonical 规格现算修复判重指纹。规则与工具侧一致：只排除操作标识，
     * 代码、数据快照、资源、运行时、依赖与选项保持相同编码。
     */
    private Optional<String> repairFingerprint(String requestJson) {
        Optional<WaitMemberDispatchProof> proof = WaitMemberDispatchProof.fromJson(objectMapper, requestJson);
        if (proof.isEmpty()) {
            return Optional.empty();
        }
        try {
            CanonicalSandboxCreateSpec spec = objectMapper.readValue(
                    proof.get().canonicalCreateSpecJson(), CanonicalSandboxCreateSpec.class);
            return Optional.of(spec.repairRequestFingerprint());
        } catch (Exception malformed) {
            log.warn("修复判重指纹无法从请求快照重建，跳过这一行：{}", malformed.getMessage());
            return Optional.empty();
        }
    }

    private static String bounded(String text) {
        return text == null || text.isBlank() ? null : SandboxJobResponses.boundedPreview(text);
    }

    private static String unavailable(String value) {
        return value == null || value.isBlank() ? "(unavailable)" : value;
    }
}
