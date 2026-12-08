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
 * 从同一次节点尝试的异步任务行计算 Python 修复回合的判定。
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
        for (AsyncToolTask row : rows) {
            if ("FAILED".equals(row.getState())) {
                repairFingerprint(row.getRequestJson()).ifPresent(fingerprints::add);
            }
        }
        // 一轮修复的事实单位是等待组，不是单条任务行：同一组里并行发出的多个 executePython
        // 属于同一批，不能按失败行数把次数加两次，也不能按 member_seq 的先后决定谁说了算。
        List<AsyncToolTask> allRows = tasks.listRecentByNodeAttemptAllTools(
                identity.runId(), identity.planGeneration(), identity.nodeId(), identity.nodeAttempt(),
                ROW_LIMIT);
        Long newestGroupId = newestGroupId(allRows, rows);
        List<Batch> batches = batchesOf(rows);
        if (batches.isEmpty()) {
            return PythonRepairRound.none(contextOf(0, fingerprints));
        }
        int attempts = 0;
        for (Batch batch : batches) {
            if (batch.outcome() == BatchOutcome.REPAIRABLE) {
                attempts++;
            }
        }
        PythonRepairContext context = contextOf(attempts, fingerprints);
        Batch current = null;
        for (Batch batch : batches) {
            if (batch.hasDispatched()) {
                current = batch;
                break;
            }
        }
        if (current == null) {
            return PythonRepairRound.none(context);
        }
        switch (current.outcome()) {
            case NONE:
                // 仍在执行或整批取消：都不是沙箱对用户代码给出的可修复失败，照常交回模型。
                return PythonRepairRound.none(context);
            case SUCCESS:
                return PythonRepairRound.none(context);
            case TERMINAL_FAILURE:
                return new PythonRepairRound.TerminalFailure("external_tool_terminal_failure", context);
            case REPAIRABLE:
            default:
                break;
        }
        if (attempts >= MAX_REPAIR_ATTEMPTS) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("python_repair_exhausted", true);
            metadata.put("max_attempts", MAX_REPAIR_ATTEMPTS);
            metadata.put("failed_request_count", fingerprints.size());
            metadata.put("python_repair_attempt", attempts - 1);
            return new PythonRepairRound.Exhausted("python_repair_exhausted", metadata, context);
        }
        AsyncToolTask latest = current.latestRepairable();
        Map<String, Object> eventMetadata = new LinkedHashMap<>();
        eventMetadata.put("python_repair_attempt", attempts);
        eventMetadata.put("failed_request_count", fingerprints.size());
        eventMetadata.put("exit_reason", WaitMemberResultPayload.exitReason(
                latest.getResultRefJson(), objectMapper));
        // 轮次开始：当前这一批就是整个节点尝试里最新的一批（含它与同批原地拒绝行）。若之后又
        // 出现了只有原地拒绝的批次，或模型改调了别的异步工具，说明上一轮的修复说明已经交过，
        // 这次只是同一轮里的续段，不重复发事件、不重复追加说明。
        boolean roundStart = current.groupId() != null && current.groupId().equals(newestGroupId);
        return new PythonRepairRound.Repair(attempts, roundStart,
                roundStart ? repairInstruction(latest, attempts) : null,
                context, eventMetadata);
    }

    private PythonRepairContext contextOf(int attempts, Set<String> fingerprints) {
        return fingerprints.isEmpty() && attempts == 0
                ? null : new PythonRepairContext(attempts, List.copyOf(fingerprints));
    }

    /** 任务行按等待组切批：等待组是同一轮模型发出的工具调用的范围。 */
    private static Long newestGroupId(List<AsyncToolTask> allRows, List<AsyncToolTask> pythonRows) {
        List<AsyncToolTask> source = allRows == null || allRows.isEmpty() ? pythonRows : allRows;
        return source.isEmpty() ? null : source.get(0).getGroupId();
    }

    private List<Batch> batchesOf(List<AsyncToolTask> rows) {
        Map<Long, List<AsyncToolTask>> grouped = new LinkedHashMap<>();
        for (AsyncToolTask row : rows) {
            Long groupId = row.getGroupId() == null ? row.getJobId() : row.getGroupId();
            grouped.computeIfAbsent(groupId, ignored -> new ArrayList<>()).add(row);
        }
        List<Batch> batches = new ArrayList<>(grouped.size());
        for (List<AsyncToolTask> groupRows : grouped.values()) {
            batches.add(Batch.of(groupRows, objectMapper));
        }
        return batches;
    }

    /**
     * 一个等待组（一批并行工具调用）的终态结论。
     *
     * <p>优先级固定，与成员序号无关：只要有不可修复的沙箱终态失败，整批按不可修复失败收尾；
     * 其次是可修复失败（整批算一次修复轮次）；再次是成功；全是取消或未完结时为无结论。</p>
     */
    private enum BatchOutcome { TERMINAL_FAILURE, REPAIRABLE, SUCCESS, NONE }

    private static final class Batch {
        private final Long groupId;
        private final boolean hasDispatched;
        private final BatchOutcome outcome;
        private final AsyncToolTask latestRepairable;

        private Batch(Long groupId, boolean hasDispatched, BatchOutcome outcome,
                      AsyncToolTask latestRepairable) {
            this.groupId = groupId;
            this.hasDispatched = hasDispatched;
            this.outcome = outcome;
            this.latestRepairable = latestRepairable;
        }

        static Batch of(List<AsyncToolTask> rows, ObjectMapper objectMapper) {
            boolean dispatched = false;
            boolean repairable = false;
            boolean terminalFailure = false;
            boolean success = false;
            AsyncToolTask latestRepairable = null;
            for (AsyncToolTask row : rows) {
                if (!dispatched(row)) {
                    continue;
                }
                dispatched = true;
                if ("FAILED".equals(row.getState())) {
                    if (repairable(row, objectMapper)) {
                        repairable = true;
                        if (latestRepairable == null) {
                            latestRepairable = row;
                        }
                    } else if (WaitMemberResultPayload.hasExitReason(
                            row.getResultRefJson(), objectMapper)) {
                        terminalFailure = true;
                    }
                } else if ("SUCCEEDED".equals(row.getState())) {
                    success = true;
                }
            }
            BatchOutcome outcome;
            if (terminalFailure) {
                outcome = BatchOutcome.TERMINAL_FAILURE;
            } else if (repairable) {
                outcome = BatchOutcome.REPAIRABLE;
            } else if (success) {
                outcome = BatchOutcome.SUCCESS;
            } else {
                outcome = BatchOutcome.NONE;
            }
            Long groupId = rows.isEmpty() ? null : rows.get(0).getGroupId();
            return new Batch(groupId, dispatched, outcome, latestRepairable);
        }

        Long groupId() {
            return groupId;
        }

        boolean hasDispatched() {
            return hasDispatched;
        }

        BatchOutcome outcome() {
            return outcome;
        }

        AsyncToolTask latestRepairable() {
            return latestRepairable;
        }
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
    private static boolean repairable(AsyncToolTask row, ObjectMapper objectMapper) {
        String result = row.getResultRefJson();
        if (!WaitMemberResultPayload.hasExitReason(result, objectMapper)) {
            return false;
        }
        return WaitMemberResultPayload.retryableForbidden(result, objectMapper)
                && WaitMemberResultPayload.repairPending(result, objectMapper)
                && WaitMemberResultPayload.NON_ZERO_EXIT.equalsIgnoreCase(
                        WaitMemberResultPayload.exitReason(result, objectMapper));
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
