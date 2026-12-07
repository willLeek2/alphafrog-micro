package world.willfrog.agent.tools.sandboxjob;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.CapacityAdmissionException;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisCapacityService;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisOperationIdentity;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReleaseOutcome;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReleaseProof;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReleaseReason;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReleaseRequest;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservation;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservationState;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisRestoreOutcome;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisTerminalRecorder;
import world.willfrog.agent.platform.dataanalysis.MemberPreparingInterruption;
import world.willfrog.agent.platform.dataanalysis.ToolJobFaultInjector;
import world.willfrog.agent.platform.wait.WaitGroupMemberExecutionContext;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;

import java.time.Instant;
import java.util.Map;

/**
 * 等待组沙箱调用的派发骨架。
 *
 * <p>本次改造之后只剩第二版调度这一条路径：一次模型回复里的异步工具先由挂起语句整组落库，
 * 派发线程再逐个建沙箱任务，把任务编号与完整证明交回成员行。这里承载与具体工具无关的
 * 部分：容量预留、请求装配、创建裁决、名额过户与派发证明的拼装；工具只提供请求、运行器、
 * 结果与计量四个适配器。</p>
 *
 * <p>第一版的运行级锚点路径（准备、附着、快路径轮询、DAG 租约与挂起移交）随本次改造删除，
 * 不再保留兼容分支。</p>
 */
public final class SandboxToolJobLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SandboxToolJobLifecycle.class);

    private SandboxToolJobLifecycle() {}

    /**
     * 生命周期框架的共享依赖束。所有字段取自工具 Bean 的既有注入；
     * {@code waitGroupStore} 与 {@code faultInjector} 允许为空（对应现有 null 检查语义）。
     */
    public record LifecycleDeps(
            DataAnalysisCapacityService capacityService,
            DataAnalysisTerminalRecorder terminalRecorder,
            WaitGroupStore waitGroupStore,
            ToolJobFaultInjector faultInjector,
            SandboxJobObservability observability,
            ObjectMapper objectMapper,
            long pollIntervalMs,
            long dagLeaseRenewAheadMs,
            long fastPathMs) {

        /** 容量账本、终态记录器与成员存储缺一不可，对应既有的接线完整性检查。 */
        public boolean wiringAvailable() {
            return capacityService != null && terminalRecorder != null && waitGroupStore != null;
        }
    }

    /** 框架只生成一份完整证明；SQL用此入口把会话占用与成员证明一起提交。 */
    @FunctionalInterface
    public interface MemberPreparingWriter {
        boolean persist(WaitMemberDispatchProof proof);
    }

    // ==================== 等待成员派发：建后台任务并把派发证明交出去 ====================

    /**
     * 等待成员派发的输入包。冻结事实（estimate/spec/指纹）由调用方的容量规划给出。
     *
     * <p>{@code alreadyReserved} 非空表示调用方已经占过 PREPARING 名额（executeQuery
     * 会话准入要先写进成员行），本方法不再调用 {@code reserve}。为空则从名额预留开始，
     * 与 executePython 成员路径一致。</p>
     */
    public record WaitGroupDispatchRequest<REQ>(
            WaitGroupMemberExecutionContext.Snapshot member,
            DataAnalysisOperationIdentity identity,
            CanonicalSandboxCreateSpec spec,
            DataAnalysisEstimate estimate,
            REQ baseRequest,
            SandboxJobRequestAdapter<REQ> requestAdapter,
            SandboxJobRunnerAdapter<REQ, ?, ?> runner,
            String toolName,
            long toolStartMs,
            DataAnalysisReservation alreadyReserved) {}

    public static <REQ> String dispatchWaitGroupMember(
            LifecycleDeps deps, WaitGroupDispatchRequest<REQ> req) {
        return dispatchWaitGroupMember(deps, req, null);
    }

    public static <REQ> String dispatchWaitGroupMember(
            LifecycleDeps deps, WaitGroupDispatchRequest<REQ> req, MemberPreparingWriter writer) {
        return dispatchWaitGroupMemberTyped(deps, req, req.runner(), writer).text();
    }

    public static <REQ> PromptText dispatchWaitGroupMemberText(
            LifecycleDeps deps, WaitGroupDispatchRequest<REQ> req) {
        return dispatchWaitGroupMemberText(deps, req, null);
    }

    public static <REQ> PromptText dispatchWaitGroupMemberText(
            LifecycleDeps deps, WaitGroupDispatchRequest<REQ> req, MemberPreparingWriter writer) {
        return dispatchWaitGroupMemberTyped(deps, req, req.runner(), writer);
    }

    /**
     * 把这次后台作业整理成挂起信号：证明里带上 canonical 规格、预估值、名额凭证与任务编号。
     *
     * <p>返回字符串时表示这次调用当场就结束了，内容是给模型看的失败文本；建好任务、或建任务
     * 结果还不明确时用挂起信号返回，不走这里。</p>
     */
    private static <REQ, RESP, L> PromptText dispatchWaitGroupMemberTyped(
            LifecycleDeps deps, WaitGroupDispatchRequest<REQ> req,
            SandboxJobRunnerAdapter<REQ, RESP, L> runner, MemberPreparingWriter writer) {
        WaitGroupMemberExecutionContext.Snapshot member = req.member();
        DataAnalysisOperationIdentity identity = req.identity();
        DataAnalysisEstimate estimate = req.estimate();
        CanonicalSandboxCreateSpec spec = req.spec();
        DataAnalysisReservation reservation = req.alreadyReserved();
        if (reservation == null) {
            try {
                reservation = deps.capacityService().reserve(identity, estimate);
            } catch (CapacityAdmissionException admission) {
                String code = admission.reason() == CapacityAdmissionException.Reason.TASK_TOO_LARGE
                        ? "DATA_ANALYSIS_TASK_TOO_LARGE"
                        : "DATA_ANALYSIS_SERVER_BUSY";
                // 名额不足与请求规模超限是明确的容量约束语义；其余 BUSY 原因（恢复中、预留身份冲突、
                // 非法恢复）不猜类别，走码默认映射，原码与具体原因文案保留。
                ToolFailureCategory capacityCategory =
                        admission.reason() == CapacityAdmissionException.Reason.TASK_TOO_LARGE
                                || admission.reason() == CapacityAdmissionException.Reason.SERVER_BUSY
                                ? ToolFailureCategory.RATE_LIMITED_OR_CAPACITY
                                : null;
                return factFailure(deps.objectMapper(), req.toolName(), code, admission.getMessage(),
                        Map.of("retryable",
                                admission.reason() != CapacityAdmissionException.Reason.TASK_TOO_LARGE),
                        capacityCategory);
            }
        }
        // 完整请求必须先于外部 createTask 落库，恢复线程才能用同一身份重放。
        REQ request;
        String createRequestJson;
        try {
            request = req.requestAdapter().enrichWithCapacity(
                    req.baseRequest(), reservation, estimate, spec);
            createRequestJson = req.requestAdapter().durableCreateRequestJson(request);
        } catch (RuntimeException requestFailure) {
            if (!releasePreDispatch(deps, reservation)) {
                return factFailure(deps.objectMapper(), req.toolName(),
                        "WAIT_GROUP_PREPARING_RELEASE_FAILED",
                        "Sandbox request could not be assembled and local capacity could not be released",
                        Map.of());
            }
            return factFailure(deps.objectMapper(), req.toolName(),
                    "WAIT_GROUP_REQUEST_INVALID",
                    "Sandbox request could not be assembled before dispatch", Map.of());
        }
        // 取消与外部 createTask 之间需要一份已经落库的请求指纹。若取消先赢，
        // 成员已不再待派发，不能继续创建一个无人负责的 Sandbox 任务。
        boolean preparingRecorded = false;
        try {
            WaitMemberDispatchProof preparingProof = proofForWaitGroup(
                    deps, spec, estimate, reservation, null, createRequestJson);
            preparingRecorded = writer != null ? writer.persist(preparingProof)
                    : deps.waitGroupStore() != null && deps.waitGroupStore().recordMemberPreparing(
                    member.groupId(), member.memberIdentity(), identity.operationId(),
                    preparingProof.toJson(deps.objectMapper()));
        } catch (world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException admission) {
            // SQL准入已确认未写入；由工具层保留原业务错误码并归还本地预约。
            throw admission;
        } catch (WaitGroupMemberPendingException pending) {
            throw pending;
        } catch (RuntimeException persistenceFailure) {
            // 自定义事务写入的异常不能被当成确认未提交；裁决与控制信号由写入器负责。
            if (writer != null) throw persistenceFailure;
            log.warn("Sandbox 创建前未能保存成员身份：{}", member.describe(), persistenceFailure);
        }
        if (!preparingRecorded) {
            // 预留只存在于本进程的容量账本中；尚未持久化创建证明，也没有发起外部请求。
            // 包括构造证明时的异常在内，都必须把这份本地预留归还。进程在此处退出时账本随进程消失。
            if (!releasePreDispatch(deps, reservation)) {
                log.error("成员创建证明未落库，且本地预留归还失败：{} reservation={}",
                        member.describe(), reservation.reservationId());
                return factFailure(deps.objectMapper(), req.toolName(), "WAIT_GROUP_PREPARING_RELEASE_FAILED",
                        "Sandbox request identity could not be saved and local capacity could not be released",
                        Map.of());
            }
            return factFailure(deps.objectMapper(), req.toolName(), "WAIT_GROUP_PREPARING_NOT_RECORDED",
                    "Sandbox request identity could not be saved before dispatch", Map.of());
        }
        if (writer != null && Thread.currentThread().isInterrupted()) {
            // 事务已确认提交，中断后的原worker不再create；完整证明交回原成员恢复。
            // 正常提交也可能在返回时才收到中断，原worker退出回执同样必须可靠写入。
            MemberPreparingInterruption.mark();
            throw pendingForWaitGroup(deps, member, spec, estimate, reservation, null, createRequestJson);
        }
        // 完整准备请求已落库，但尚未调用沙箱；故障信号不能被下方 RPC 异常裁决捕获。
        hitFaultPoint(deps, member.runId(), ToolJobFaultInjector.BEFORE_SANDBOX_SUBMIT);
        long createStartMs = System.currentTimeMillis();
        SandboxCreateVerdict verdict;
        String workspaceRefusalCode = null;
        try {
            deps.observability().installDebugRpcAttachments();
            RESP response = runner.createTask(request);
            workspaceRefusalCode = runner.workspaceRefusalCodeOf(response);
            if (workspaceRefusalCode != null) {
                L lookup = runner.lookupRaw(identity.operationId());
                verdict = runner.verdictFromLookupForMemberPath(
                        lookup, spec.requestFingerprint(), "");
            } else {
                verdict = runner.verdictOf(response, request);
            }
        } catch (Exception createFailure) {
            ModelSendBlocks.rethrowIfBlocked(createFailure);
            verdict = runner.verdictOfFailure(createFailure, request);
        }
        if (workspaceRefusalCode != null && verdict instanceof SandboxCreateVerdict.Absent) {
            WaitMemberDispatchProof refused = proofForWaitGroup(
                    deps, spec, estimate, reservation, null, createRequestJson)
                    .withWorkspaceRefusal(workspaceRefusalCode);
            boolean recorded = deps.waitGroupStore().recordMemberWorkspaceRefusal(
                    member.groupId(), member.memberIdentity(), identity.operationId(),
                    spec.requestFingerprint(), refused.toJson(deps.objectMapper()));
            if (!recorded) {
                throw pendingForWaitGroup(deps, member, spec, estimate, reservation,
                        null, createRequestJson);
            }
            throw new WaitGroupMemberPendingException(refused,
                    "workspace refused the persisted Python request: " + workspaceRefusalCode);
        }
        if (verdict instanceof SandboxCreateVerdict.Absent absent) {
            // 即使当前回查不存在，原 create RPC 仍可能迟到；接收侧会先写稳定取消墓碑，
            // 再按 Sandbox 的真实取消终态结算容量与用量。
            log.info("成员创建当前未找到，交给结果接收侧写取消墓碑并收尾：{} 原因={}",
                    member.describe(), absent.detail());
            throw pendingForWaitGroup(deps, member, spec, estimate, reservation, null, createRequestJson);
        }
        if (verdict instanceof SandboxCreateVerdict.Unknown unknown) {
            // 还没有结论：名额留着，成员照样按执行中记，由结果接收侧按外部作业身份回查。
            // 这条路上既不能释放名额，也不能把成员记成失败——两种做法都会让一个可能真实存在的
            // 后台任务无人负责。
            log.warn("成员建任务的结果还没被证实，先按执行中记，由结果接收侧回查：{} 原因={}",
                    member.describe(), unknown.detail());
            throw pendingForWaitGroup(deps, member, spec, estimate, reservation, null, createRequestJson);
        }
        String taskId = ((SandboxCreateVerdict.Confirmed) verdict).taskId();
        // 沙箱任务身份已确认，但带任务编号的派发证明尚未交给调用方落库。
        hitFaultPoint(deps, member.runId(), ToolJobFaultInjector.AFTER_SANDBOX_ACCEPTED);
        // 任务编号与 canonical 指纹都确认之后，名额凭证从「准备中」改成绑在这个任务上。
        DataAnalysisReservation attached = transitionReservation(
                reservation, DataAnalysisReservationState.TASK_ATTACHED, taskId);
        // 容量账本必须接受同一份名额的附着状态，这道检查与旧路径一致。账本不接受时不能当成派发失败：
        // 沙箱任务已经真实存在，把这次调用记成失败就再也没人认领它。所以证明照写、成员照转后台，
        // 冲突只留在日志里，由结果接收侧按证明收尾时再遇到。
        if (deps.capacityService().restoreReservation(attached) == DataAnalysisRestoreOutcome.CONFLICT) {
            log.error("等待成员的名额附着被容量账本拒绝，仍按执行中记：{} taskId={}",
                    member.describe(), taskId);
        }
        deps.observability().emit("sandbox_create_task", Map.of(
                "durationMs", System.currentTimeMillis() - createStartMs,
                "status", "OK",
                "taskId", taskId,
                "operationId", identity.operationId()));
        throw pendingForWaitGroup(deps, member, spec, estimate, attached, taskId, createRequestJson);
    }

    /**
     * 把这次后台作业整理成挂起信号：证明里带上 canonical 规格、预估值、名额凭证与任务编号。
     *
     * <p>这些事实是结果接收侧收尾的全部依据，所以在这里一次拼完整再带出去。任务编号为空表示
     * 建任务的结果还没有被证实。</p>
     */
    private static WaitGroupMemberPendingException pendingForWaitGroup(
            LifecycleDeps deps,
            WaitGroupMemberExecutionContext.Snapshot member,
            CanonicalSandboxCreateSpec spec,
            DataAnalysisEstimate estimate,
            DataAnalysisReservation reservation,
            String taskId,
            String createRequestJson) {
        WaitMemberDispatchProof proof = proofForWaitGroup(
                deps, spec, estimate, reservation, taskId, createRequestJson);
        return new WaitGroupMemberPendingException(proof,
                "wait group member dispatched: " + member.describe());
    }

    private static WaitMemberDispatchProof proofForWaitGroup(
            LifecycleDeps deps,
            CanonicalSandboxCreateSpec spec,
            DataAnalysisEstimate estimate,
            DataAnalysisReservation reservation,
            String taskId,
            String createRequestJson) {
        return new WaitMemberDispatchProof(
                createRequestJson == null
                        ? WaitMemberDispatchProof.CURRENT_SCHEMA_VERSION
                        : WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION,
                reservation.identity().operationId(),
                taskId,
                spec.requestFingerprint(),
                toJsonOrThrow(deps.objectMapper(), "canonical 请求规格", spec),
                toJsonOrThrow(deps.objectMapper(), "预估值", estimate),
                toJsonOrThrow(deps.objectMapper(), "名额预留凭证", reservation),
                Instant.now().toString(), createRequestJson);
    }

    /** 序列化不成功就抛错：写不出派发证明时宁可让这次调用失败，也不能交出一份不完整的证明。 */
    private static String toJsonOrThrow(ObjectMapper objectMapper, String what, Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            throw new IllegalStateException(what + "写不成 JSON", e);
        }
    }

    // ==================== 名额与状态的共用小步 ====================

    /** 派发前的名额释放（创建尚未开始或证明未落库时的归还路径）。 */
    public static boolean releasePreDispatch(LifecycleDeps deps, DataAnalysisReservation reservation) {
        return releasePreDispatch(deps, reservation, DataAnalysisReleaseReason.CREATE_NOT_STARTED);
    }

    public static boolean releasePreDispatch(
            LifecycleDeps deps, DataAnalysisReservation reservation, DataAnalysisReleaseReason reason) {
        DataAnalysisReleaseOutcome outcome = deps.capacityService().releaseReservation(
                new DataAnalysisReleaseRequest(
                reservation,
                new DataAnalysisReleaseProof.PreDispatchAbort(reservation.identity()),
                reason));
        return outcome == DataAnalysisReleaseOutcome.RELEASED
                || outcome == DataAnalysisReleaseOutcome.ALREADY_RELEASED;
    }

    /** 只改状态的名额迁移：其余身份字段完全不变。 */
    public static DataAnalysisReservation transitionReservation(
            DataAnalysisReservation current,
            DataAnalysisReservationState state,
            String taskId) {
        return new DataAnalysisReservation(
                current.reservationId(), current.identity(), current.resourceClass(),
                current.capacityUnits(), state, taskId, current.acquiredAt());
    }

    /** 编码本流程产生的协议、所有权和容量拒绝事实。 */
    private static PromptText factFailure(ObjectMapper mapper, String tool, String code,
                                          String message, Map<String, Object> details) {
        return PromptText.runtimeData(SandboxJobResponses.fail(mapper, tool, code, message, details));
    }

    private static PromptText factFailure(ObjectMapper mapper, String tool, String code,
                                          String message, Map<String, Object> details, ToolFailureCategory category) {
        return PromptText.runtimeData(SandboxJobResponses.fail(mapper, tool, code, message, details, category));
    }

    /** 命中验收故障点；未注入故障器时静默跳过。 */
    private static void hitFaultPoint(LifecycleDeps deps, String runId, String checkpoint) {
        if (deps.faultInjector() != null) {
            deps.faultInjector().hit(runId, checkpoint);
        }
    }
}
