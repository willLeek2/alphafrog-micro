package world.willfrog.agentlangchain.facade;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.platform.dataanalysis.ToolJobRunDisposition;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunIntentView;
import world.willfrog.agent.platform.orchestration.CancelRunOutcome;
import world.willfrog.agent.platform.orchestration.RunCancellationStore;
import world.willfrog.agent.platform.service.AgentRunCreditSettlementService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipeline;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.control.dualpool.SchedulerVersionPolicy;
import world.willfrog.agentlangchain.control.scheduler.LangchainSchedulerMetrics;
import world.willfrog.agentlangchain.tooljob.CanceledWaitMemberStopWorker;
import world.willfrog.agentlangchain.tooljob.ToolJobAnchorService;
import world.willfrog.agentlangchain.tooljob.ToolJobFinalizer;
import world.willfrog.alphafrogmicro.agent.idl.AgentEmpty;
import world.willfrog.alphafrogmicro.agent.idl.CancelAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.DeleteAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.PauseAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.ResumeAgentRunRequest;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Agent run 的生命周期控制服务 —— 取消（cancel）、暂停（pause）、恢复（resume）、删除（delete）。
 *
 * <h2>状态机</h2>
 * <pre>
 * RECEIVED → PLANNING → EXECUTING → SUMMARIZING → COMPLETED
 *                     ↘ (cancel) → CANCELED
 *                     ↘ (pause)  → WAITING   → (resume) → RECEIVED（重新执行）
 *                                                               (delete)  → （清除）
 * </pre>
 *
 * <h2>cancel 的主要步骤</h2>
 * <ol>
 *   <li>部署归属经 {@code RunOwnershipGateway.requireOwnedRunForUser} 校验</li>
 *   <li>forceFlush observability，再拼取消快照</li>
 *   <li>{@code RunCancellationStore.cancelRunInTransaction} 同一笔 PostgreSQL
 *       事务改运行主记录、等待组、工作项、未完结异步任务与停机意图</li>
 *   <li>方法返回后追加 CANCELED 事件、写 Redis、异步唤醒停机工人、在短事务里通知子运行意图；
 *       {@code TERMINAL_WRITTEN} 与 {@code CANCEL_INTENT_RECORDED} 都结算费用，
 *       只有终态写入成功时才归档工作区</li>
 * </ol>
 *
 * <h2>resume 的特殊处理</h2>
 * <p>如果请求带有 {@code planOverrideJson}，会先清除旧 plan 再存入新 plan，
 * 然后重置 run 状态为 RECEIVED 并异步启动新一次执行。</p>
 *
 *
 * @see LangchainRunReadService 读路径，提供 requireWritableRun
 * @see LangchainLinearRunPipeline 异步执行入口
 * @see AgentRunObservabilityService observability 落盘
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LangchainRunControlService {

    private final LangchainRunReadService runReadService;
    private final AgentRunMapper runMapper;
    private final AgentRunEventService agentEventService;
    private final AgentRunStateStore stateStore;
    private final AgentRunObservabilityService agentObservabilityService;
    private final LangchainLinearRunPipeline pipeline;
    private final AgentRunCreditSettlementService creditSettlementService;
    private final ToolJobAnchorService anchorService;
    private final AgentRunFinalizationService finalizationService;
    private final RunOwnershipGateway ownershipGateway;
    private final RunCancellationStore runCancellationStore;

    @Autowired(required = false)
    private LangchainSchedulerMetrics schedulerMetrics;

    @Autowired(required = false)
    private SchedulerVersionPolicy schedulerVersionPolicy;

    @Autowired(required = false)
    private DualPoolRunAdmissionRegistry dualPoolRunAdmissionRegistry;

    @Autowired(required = false)
    private CanceledWaitMemberStopWorker canceledWaitMemberStopWorker;

    @Autowired(required = false)
    private ChildRunIntentStore childRunIntentStore;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    /**
     * 取消提交后唤醒停机工人用的执行器。必须按名字注入：上下文里还有三个 {@code TaskExecutor}
     * bean，按类型注入会在启动时抛出 {@code NoUniqueBeanDefinitionException}。
     * 未注入时另开守护线程。单测可注入同步执行器，便于断言 {@code runBatch} 已被调用。
     */
    @Autowired(required = false)
    @Qualifier("cancelPostCommitExecutor")
    private TaskExecutor cancelPostCommitExecutor;

    @Autowired
    private AgentRunFamilyDeletionService familyDeletionService;

    @Autowired(required = false)
    private RunWorkspaceDeletionCoordinator workspaceDeletionCoordinator;

    /**
     * 删除 run 及其关联的状态数据（Redis）。
     * 仅允许在非运行状态下删除；正在执行的 run 需要先 cancel 或 pause。
     */
    public AgentEmpty deleteRun(DeleteAgentRunRequest request) {
        AgentRun run = runReadService.requireWritableRun(request.getId(), request.getUserId());
        rejectDirectChildControl(run);
        if (familyDeletionService == null) {
            throw new IllegalStateException("调用树删除服务不可用");
        }
        AgentRunFamilyDeletionService.DeletionPlan deletion =
                familyDeletionService.beginDeletion(run.getId(), run.getUserId());
        if (!deletion.workspaceRunIds().isEmpty()) {
            if (workspaceDeletionCoordinator == null) {
                throw new IllegalStateException("沙箱工作区删除协调服务暂不可用，请稍后重试");
            }
            workspaceDeletionCoordinator.sealFindAndDelete(deletion.workspaceRunIds());
        }
        for (String deletedRunId : familyDeletionService.finishDeletionAfterResourcesConfirmed(
                run.getId(), run.getUserId(), deletion.runIds())) {
            stateStore.clear(deletedRunId);
        }
        return AgentEmpty.newBuilder().build();
    }

    /**
     * 取消正在进行的 run。终态不可恢复。
     * 已在终态的 run 直接返回当前状态（幂等）。
     * 本方法没有 Spring 事务；数据库写入由 {@link RunCancellationStore#cancelRunInTransaction}
     * 提交后再做事件、Redis、停机与子运行通知。
     */
    public world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage cancelRun(CancelAgentRunRequest request) {
        return cancelRunWhileActive(request);
    }

    private world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage cancelRunWhileActive(
            CancelAgentRunRequest request) {
        ownershipGateway.requireOwnedRunForUser(request.getId(), request.getUserId());
        AgentRun run = runReadService.requireWritableRun(request.getId(), request.getUserId());
        if (isTerminal(run.getStatus())) {
            return AgentLangchainRunMessageMapper.toRunMessage(run);
        }
        String runId = run.getId();
        String userId = run.getUserId();
        agentObservabilityService.forceFlush(runId);
        String snapshot = agentObservabilityService.attachObservabilityToSnapshot(
                runId, run.getSnapshotJson(), AgentRunStatus.CANCELED);
        OffsetDateTime interruptedExpiresAt = agentEventService.nextInterruptedExpiresAt();
        CancelRunOutcome outcome = runCancellationStore.cancelRunInTransaction(
                runId, userId, snapshot, interruptedExpiresAt);
        if (outcome == CancelRunOutcome.NOT_APPLIED) {
            AgentRun current = ownershipGateway.requireOwnedRunForUser(runId, userId);
            if (!isTerminal(current.getStatus())) {
                log.warn("Cancel state changed during terminal write; retrying once: runId={} status={}",
                        runId, current.getStatus());
                String retrySnapshot = agentObservabilityService.attachObservabilityToSnapshot(
                        runId, current.getSnapshotJson(), AgentRunStatus.CANCELED);
                outcome = runCancellationStore.cancelRunInTransaction(
                        runId, userId, retrySnapshot, agentEventService.nextInterruptedExpiresAt());
            }
        }
        if (outcome == CancelRunOutcome.STATE_CHANGED) {
            log.warn("取消快照写入时 Run 状态已经变化: runId={}", runId);
            return AgentLangchainRunMessageMapper.toRunMessage(
                    restoreRedisAfterLostCancelWrite(runId, userId));
        }
        if (outcome == CancelRunOutcome.NOT_APPLIED) {
            AgentRun restored = restoreRedisAfterLostCancelWrite(runId, userId);
            if (!isTerminal(restored.getStatus())) {
                log.warn("Cancel state changed again; caller must retry: runId={} status={}",
                        runId, restored.getStatus());
                throw new IllegalStateException(
                        "cancel_state_changed: unable to persist cancel after concurrent change");
            }
            return AgentLangchainRunMessageMapper.toRunMessage(restored);
        }
        if (outcome == CancelRunOutcome.TERMINAL_WRITTEN && schedulerMetrics != null) {
            schedulerMetrics.recordCompletion(AgentRunStatus.CANCELED);
        }
        runPostCommitCancelActions(runId, userId);
        if (outcome == CancelRunOutcome.TERMINAL_WRITTEN) {
            publishFinalizedEventSafely(runId, userId, AgentRunStatus.CANCELED);
        }
        settleCancelSafely(runId, userId);
        AgentRun refreshed = runReadService.requireReadableRun(runId, userId);
        if (outcome == CancelRunOutcome.CANCEL_INTENT_RECORDED) {
            return AgentLangchainRunMessageMapper.toRunMessage(refreshed).toBuilder()
                    .setStatus(AgentRunStatus.CANCELED.name())
                    .build();
        }
        return AgentLangchainRunMessageMapper.toRunMessage(refreshed);
    }

    private void runPostCommitCancelActions(String runId, String userId) {
        try {
            agentEventService.append(runId, userId, "CANCELED", Map.of(
                    "run_id", runId,
                    "engine", "agentLangchainService"));
        } catch (RuntimeException e) {
            log.error("取消已提交后追加取消事件失败: runId={}", runId, e);
        }
        try {
            stateStore.markRunStatus(runId, AgentRunStatus.CANCELED.name());
        } catch (RuntimeException e) {
            log.error("取消已提交后写入 Redis 运行状态失败: runId={}", runId, e);
        }
        wakeStopWorkerAfterCommit(runId);
        try {
            notifyChildRunsAfterParentCancel(runId);
        } catch (RuntimeException e) {
            log.error("取消已提交后通知子运行失败: runId={}", runId, e);
        }
    }

    /**
     * 停机工人会同步调用沙箱服务，不能占着用户取消请求的线程。
     * 执行失败记日志，不把异常抛回取消接口。
     */
    private void wakeStopWorkerAfterCommit(String runId) {
        if (canceledWaitMemberStopWorker == null) {
            return;
        }
        Runnable wake = () -> {
            try {
                canceledWaitMemberStopWorker.runBatch();
            } catch (RuntimeException e) {
                log.error("取消已提交后唤醒停机工人失败: runId={}", runId, e);
            }
        };
        try {
            if (cancelPostCommitExecutor != null) {
                cancelPostCommitExecutor.execute(wake);
            } else {
                Thread thread = new Thread(wake, "langchain-cancel-stop-worker");
                thread.setDaemon(true);
                thread.start();
            }
        } catch (RuntimeException e) {
            log.error("取消已提交后提交停机工人任务失败: runId={}", runId, e);
        }
    }

    private void notifyChildRunsAfterParentCancel(String parentRunId) {
        if (childRunIntentStore == null) {
            return;
        }
        long afterIntentId = 0;
        while (true) {
            List<ChildRunIntentView> page = childRunIntentStore.listUnsettledByParent(
                    parentRunId, afterIntentId, 100);
            if (page.isEmpty()) {
                break;
            }
            for (ChildRunIntentView intent : page) {
                afterIntentId = intent.intentId();
                if (intent.acceptedAt() == null) {
                    runInShortTransaction(() ->
                            childRunIntentStore.cancelUnacceptedIfParentChanged(intent.intentId()));
                } else if (intent.childRunId() != null && !intent.childRunId().isBlank()) {
                    runInShortTransaction(() ->
                            childRunIntentStore.requestCancellation(intent.childRunId()));
                }
            }
        }
    }

    /**
     * {@code cancelUnacceptedIfParentChanged} 与 {@code requestCancellation} 标注了
     * {@code MANDATORY}，必须已经处在事务里。这段短事务发生在取消事务提交之后，
     * 写法与 {@code PersistentChildRunLifecycleReconciler} 相同。
     */
    private void runInShortTransaction(Runnable action) {
        if (transactionManager == null) {
            action.run();
            return;
        }
        new TransactionTemplate(transactionManager).execute(status -> {
            action.run();
            return null;
        });
    }

    private void settleCancelSafely(String runId, String userId) {
        try {
            creditSettlementService.settleAsync(runId, userId);
        } catch (Exception settleEx) {
            log.warn("Failed to schedule settlement on langchain cancel: runId={} err={}",
                    runId, settleEx.getMessage());
        }
    }

    /** 工作区归档事件发送失败时走数据库轮询备用路径，不能反向破坏已经提交的取消终态。 */
    private void publishFinalizedEventSafely(String runId, String userId, AgentRunStatus status) {
        try {
            finalizationService.publishFinalizedEvent(runId, userId, status.name());
        } catch (RuntimeException e) {
            log.warn("Workspace finalization publish failed after terminal commit: "
                    + "runId={} status={} err={}", runId, status, e.getMessage(), e);
        }
    }

    /**
     * 暂停 run：状态改为 WAITING，可被 resume 恢复。
     * 已在终态的 run 直接返回（幂等）。
     * 等待长工具结果（WAITING_TOOL_JOB）的 run 也可以暂停：先在锚点上写暂停处置
     * （autoResume=false + runDisposition=PAUSED，与取消处置对称），再把状态写成
     * WAITING——顺序不能反，否则长工具终态到达时收尾器的条件更新会因状态已离开
     * WAITING_TOOL_JOB 而命中 0 行，配额释放与终态事件随之丢失。处置写失败
     * （任务已被替换、或取消/检查点失败已先落处置）时本次暂停整体失败关闭，
     * Run 保持原状。
     */
    public world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage pauseRun(PauseAgentRunRequest request) {
        return pauseRunWhileActive(request);
    }

    private world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage pauseRunWhileActive(
            PauseAgentRunRequest request) {
        ownershipGateway.requireOwnedRunForUser(request.getId(), request.getUserId());
        AgentRun run = runReadService.requireWritableRun(request.getId(), request.getUserId());
        rejectDirectChildControl(run);
        if (SchedulerVersion.isRetiredRaw(run.getSchedulerVersion())) {
            throw new IllegalStateException("历史调度器版本的运行不再支持暂停；请新建运行");
        }
        if (schedulerVersionPolicy != null) {
            schedulerVersionPolicy.versionOf(run);
        }
        if (isTerminal(run.getStatus())) {
            return AgentLangchainRunMessageMapper.toRunMessage(run);
        }
        if (run.getStatus() == AgentRunStatus.WAITING_TOOL_JOB) {
            persistPauseDispositionOrAbort(run);
        }
        String snapshot = agentObservabilityService.attachObservabilityToSnapshot(
                run.getId(), run.getSnapshotJson(), AgentRunStatus.WAITING);
        int paused = runMapper.pauseSnapshotWithTtl(
                run.getId(), run.getUserId(), run.getStatus(), snapshot,
                agentEventService.nextInterruptedExpiresAt());
        if (paused != 1) {
            log.warn("暂停写入时 Run 状态已经变化: runId={}", run.getId());
            return AgentLangchainRunMessageMapper.toRunMessage(
                    ownershipGateway.requireOwnedRunForUser(run.getId(), run.getUserId()));
        }
        agentEventService.append(run.getId(), run.getUserId(), "PAUSED", Map.of(
                "run_id", run.getId(),
                "engine", "agentLangchainService"));
        stateStore.markRunStatus(run.getId(), AgentRunStatus.WAITING.name());
        return AgentLangchainRunMessageMapper.toRunMessage(runReadService.requireReadableRun(run.getId(), run.getUserId()));
    }

    /**
     * 恢复被暂停或失败的 run。如果请求带有 planOverrideJson，
     * 先清除旧 plan 再存入新 plan，然后重置状态为 RECEIVED 异步重新执行。
     */
    public world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage resumeRun(ResumeAgentRunRequest request) {
        return resumeRunWhileActive(request);
    }

    private world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage resumeRunWhileActive(
            ResumeAgentRunRequest request) {
        // 归属判定在 gateway 的受理入口完成，之后才允许读取服务执行既有的过期收敛副作用。
        ownershipGateway.requireOwnedRunForUser(request.getId(), request.getUserId());
        AgentRun run = runReadService.requireWritableRun(request.getId(), request.getUserId());
        rejectDirectChildControl(run);
        if (SchedulerVersion.isRetiredRaw(run.getSchedulerVersion())) {
            throw new IllegalStateException("历史调度器版本的运行不再支持恢复；请新建运行");
        }
        if (run.getStatus() == AgentRunStatus.EXPIRED) {
            throw new IllegalStateException("run expired");
        }
        if (run.getStatus() != AgentRunStatus.FAILED
                && run.getStatus() != AgentRunStatus.CANCELED
                && run.getStatus() != AgentRunStatus.WAITING) {
            return AgentLangchainRunMessageMapper.toRunMessage(run);
        }
        if (schedulerVersionPolicy != null && dualPoolRunAdmissionRegistry != null
                && schedulerVersionPolicy.isDualPool(run)
                && !dualPoolRunAdmissionRegistry.isKnownInCurrentProcess(run.getId())) {
            throw new IllegalStateException(
                    "双池 Run 来自本次进程启动之前，不能自动恢复；请新建 Run");
        }
        boolean dualPoolRun = schedulerVersionPolicy != null
                && dualPoolRunAdmissionRegistry != null
                && schedulerVersionPolicy.isDualPool(run);
        DualPoolRunAdmissionRegistry.Admission dualPoolReservation = null;
        if (dualPoolRun) {
            dualPoolReservation = dualPoolRunAdmissionRegistry.admitExistingRunWithLease(run.getId());
            if (!dualPoolReservation.admitted()) {
                throw new IllegalStateException("双池业务准入名额已满，请稍后重试");
            }
        }
        boolean durableReceived = false;
        try {
            rejectUnsettledCanceledSqlSessionBeforeResume(run);
            disposePausedAnchorBeforeResume(run);
            if (request.getPlanOverrideJson() != null && !request.getPlanOverrideJson().isBlank()) {
                stateStore.clearTasks(run.getId());
                stateStore.storePlanOverride(run.getId(), request.getPlanOverrideJson());
            }
            if (runMapper.resetForResume(
                    run.getId(), run.getUserId(), agentEventService.nextTtlExpiresAt()) != 1) {
                throw new IllegalStateException("Run 状态已变化，无法恢复到待执行");
            }
            if (dualPoolReservation != null && dualPoolReservation.admitted()
                    && !dualPoolRunAdmissionRegistry.activateReservedAdmission(
                    run.getId(), dualPoolReservation)) {
                throw new IllegalStateException("恢复已落库，但双池准入预留无法激活");
            }
            // 数据库状态已经进入 RECEIVED。后续辅助状态或提示投递即使失败，也不能释放
            // 双池业务名额；保留准入后，数据库扫描仍能把这条 Run 重新交给协调池。
            durableReceived = true;
            agentEventService.append(run.getId(), run.getUserId(), "WORKFLOW_RESUMED", Map.of(
                    "run_id", run.getId(),
                    "engine", "agentLangchainService"));
            stateStore.markRunStatus(run.getId(), AgentRunStatus.RECEIVED.name());
            AgentRun refreshed = runMapper.findByIdAndUser(run.getId(), run.getUserId());
            if (refreshed == null) {
                throw new IllegalStateException("恢复领取后无法读取 Run");
            }
            // 这一行把 Run 重新交给全局调度闸门：线程池有空位就立刻执行，满了就进有界优先级
            // 队列排队；手动恢复和长工具自动恢复走的是同一个调度入口。调度器和队列都满时
            // 这一行会直接抛「队列已满」异常，调用方收到失败，不会阻塞等待。
            pipeline.launchAsync(refreshed);
            return AgentLangchainRunMessageMapper.toRunMessage(refreshed);
        } catch (RuntimeException e) {
            if (dualPoolReservation != null && dualPoolReservation.admitted() && !durableReceived) {
                dualPoolRunAdmissionRegistry.rollbackReservedAdmission(
                        run.getId(), dualPoolReservation);
            }
            throw e;
        }
    }

    /** 取消SQL成员尚未收尾时，不能先修改恢复计划或重新启动同一Run。 */
    private void rejectUnsettledCanceledSqlSessionBeforeResume(AgentRun run) {
        if (!"DUAL_POOL_V2".equals(run.getSchedulerVersion())) return;
        ToolJobAnchor anchor = anchorService.loadAnchor(run.getId());
        if (anchor != null && "executeQuery".equals(anchor.getToolName())
                && "CANCELED".equals(anchor.getRunDisposition())
                && anchor.getOperationId() != null && !anchor.getOperationId().isBlank()) {
            throw new IllegalStateException("SQL查询取消仍在收尾，请在原会话清理后重试恢复");
        }
    }

    /**
     * 暂停一个正在等待长工具的 Run 的前置动作：把暂停处置写进锚点。
     * 与 cancelRun 的处置写法对称——只合并两个字段，不重写整份锚点；
     * 返回 0 时重读一次（任务可能刚被第二个长工具替换），仍失败则放弃本次暂停。
     * 锚点不存在（刚好被清理的极小窗口）时什么都不写，按普通暂停继续。
     */
    private void persistPauseDispositionOrAbort(AgentRun run) {
        String runId = run.getId();
        ToolJobAnchor toolAnchor = anchorService.loadAnchor(runId);
        if (toolAnchor == null || toolAnchor.getOperationId() == null
                || toolAnchor.getOperationId().isBlank()) {
            return;
        }
        boolean persisted = anchorService.persistPauseDisposition(
                runId, toolAnchor.getOperationId(), run.getStatus());
        if (!persisted) {
            ToolJobAnchor current = anchorService.loadAnchor(runId);
            if (current != null && current.getOperationId() != null
                    && !current.getOperationId().isBlank()
                    && !current.getOperationId().equals(toolAnchor.getOperationId())) {
                persisted = anchorService.persistPauseDisposition(
                        runId, current.getOperationId(), run.getStatus());
            }
        }
        if (!persisted) {
            log.warn("Pause CAS failed for run={}: unable to persist pause disposition — "
                    + "run left untouched (cancel or checkpoint disposition may have won the race).",
                    runId);
            throw new IllegalStateException(
                    "pause_anchor_disposition_failed: unable to persist pause disposition");
        }
        log.info("Pause run={} while waiting for tool job: persisted pause disposition", runId);
    }

    /**
     * 恢复前的遗留锚点处置：只处理「暂停时长工具还没跑完」留下的锚点
     * （runDisposition=PAUSED）。长工具仍在跑（锚点还没有终态字段）时拒绝恢复——
     * 此时重新调度会让工作流与在途工具的清理链交错；清理链正在走时同样拒绝，
     * 收尾器/对账器几秒内会跑完，用户稍后重试即可。清理链已走完的，先按栅栏
     * 清掉锚点再放行重新调度（重新调度后该 todo 会重新执行：暂停期间到达的
     * 工具结果不进手动恢复路径，这是本批的明确取舍）。清锚点失败（并发处置
     * 已改变状态）则整个恢复失败关闭。
     * 其他处置标记（取消/DAG 系等）的遗留锚点不由这里处理，交给既有恢复机器。
     */
    private void disposePausedAnchorBeforeResume(AgentRun run) {
        ToolJobAnchor anchor = anchorService.loadAnchor(run.getId());
        if (anchor == null || anchor.getOperationId() == null
                || anchor.getOperationId().isBlank()) {
            return;
        }
        if ("PREPARING".equals(anchor.getAnchorState())
                || "WORKSPACE_REFUSED".equals(anchor.getAnchorState())) {
            throw new IllegalStateException(
                    "Python workspace call is still being settled: retry resume after cleanup");
        }
        if (!ToolJobRunDisposition.PAUSED.equals(anchor.getRunDisposition())) {
            return;
        }
        if (anchor.getTerminalStatus() == null || anchor.getTerminalStatus().isBlank()) {
            throw new IllegalStateException(
                    "run is paused while a long-running tool job is still in flight: "
                    + "wait for the tool to finish (cleanup runs automatically within seconds), "
                    + "or cancel the run instead");
        }
        if (!ToolJobFinalizer.isCleanupChainComplete(anchor)) {
            throw new IllegalStateException(
                    "tool job finished but cleanup is still in progress: retry resume in a few seconds");
        }
        if (!anchorService.clearPausedAnchor(run.getId(), anchor.getOperationId())) {
            throw new IllegalStateException(
                    "resume_anchor_clear_failed: run state changed concurrently, retry");
        }
        log.info("Resume run={}: cleared finalized paused anchor operationId={}",
                run.getId(), anchor.getOperationId());
    }

    /**
     * 取消事务没有写入成功时，用数据库现状恢复 Redis，避免调用方看到过期的取消中状态。
     */
    private AgentRun restoreRedisAfterLostCancelWrite(String runId, String userId) {
        AgentRun current = ownershipGateway.requireOwnedRunForUser(runId, userId);
        if (current.getStatus() != null) {
            try {
                stateStore.markRunStatus(runId, current.getStatus().name());
            } catch (RuntimeException e) {
                log.warn("取消条件写未命中后恢复 Redis 状态失败: runId={} status={} err={}",
                        runId, current.getStatus(), e.getMessage());
            }
        }
        return current;
    }

    /** COMPLETED / PARTIAL / FAILED / CANCELED / EXPIRED 均为不可逆终态 */
    private boolean isTerminal(AgentRunStatus status) {
        return status == AgentRunStatus.COMPLETED
                || status == AgentRunStatus.PARTIAL
                || status == AgentRunStatus.FAILED
                || status == AgentRunStatus.CANCELED
                || status == AgentRunStatus.EXPIRED;
    }

    private void rejectDirectChildControl(AgentRun run) {
        if (run != null && runMapper.isChildRun(run.getId())) {
            throw new IllegalStateException("子代理是内部执行记录，请通过父 Run 管理");
        }
    }

}
