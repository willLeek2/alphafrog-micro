package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException;
import world.willfrog.agent.platform.event.AgentRunFinalizedEvent;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.MemberCompletionResult;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapterRegistry;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapters;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResultAdapter;
import world.willfrog.agent.tools.python.PythonSandboxJobRunnerAdapter;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agentlangchain.extension.ReleaseDecision;
import world.willfrog.agentlangchain.extension.ReleaseMemberFacts;
import world.willfrog.agentlangchain.extension.ReleasePolicyExtension;
import world.willfrog.agentlangchain.extension.ReleasePolicyUnavailableException;
import world.willfrog.agentlangchain.extension.RunReleasePolicy;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRecoveryDispatcher;
import world.willfrog.agentlangchain.control.dualpool.DualPoolSchedulerSettings;
import world.willfrog.agentlangchain.control.dualpool.FrozenEffectiveSettings;
import world.willfrog.agentlangchain.control.dualpool.RecoveryBackoff;
import world.willfrog.agentlangchain.execution.WaitMemberResultPayload;
import world.willfrog.agentlangchain.gateway.LaneScopeGateway;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelOutcome;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskResultRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskStatusRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.OperationCancelTarget;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 等待成员的结果接收：把已经转后台的 {@code executePython} 的终态接回成员行。
 *
 * <p>成员转后台之后，原来的执行线程已经交还了名额、不再守着这个工具调用，所以结果必须有别人去收。
 * 这一路按成员行的下次查询时间有界地取一批，逐个去问沙箱那个作业的终态：确认终态就把结果写成
 * 成员行的终态（与同步执行时同一份载荷），整组齐备时叫一声恢复分发器，让下一段接着跑。</p>
 *
 * <p>写成员终态之前先把归属核对齐：这条成员属于哪个组、哪个计划代际、哪个节点的哪一段，以及那一段
 * 挂起时的上下文版本与上报时的 Run 控制版本。核对写在 {@code completeMember} 那条语句里，条件不成立
 * 就一行都不写——旧 Worker、作废的计划代际、已经换段的成员都不该把等待链往前推。</p>
 *
 * <p>还没到终态就按退避推后下次查询时间：短任务几秒内就问到了，长任务稀疏下来，不让一批长任务
 * 每一轮都占满查询名额。推后只写成员行自己的时间，不影响别的成员。</p>
 *
 * <p>写成员终态之前先把这次后台作业的名额与用量收尾（{@link WaitMemberSettlement}）：名额还回去、
 * 用量记下来。收尾没成就不写终态、把这条成员按退避推后，下一轮拿同一份证明重来——反过来先写终态
 * 再收尾的话，进程在两步之间退出就再也没人回来收尾了（落了终态的成员不在「执行中」的扫描口径里）。</p>
 */
@Component
@Slf4j
public class WaitMemberResultReceiver {

    /** 沙箱任务的三个规范终态，加上「结果已永久丢失」这一种：四种都算有结论。 */
    private static final String SUCCEEDED = "SUCCEEDED";
    private static final String CANCELED = "CANCELED";
    private static final String RESULT_LOST = "RESULT_LOST";
    /** 夹具策略点了同一个等待组里不存在的成员时写的错误码。 */
    private static final String POLICY_PEER_UNKNOWN = "acceptance_fixture_policy_peer_unknown";
    /**
     * 夹具这一侧读不出来（身份中途变了、本进程记住的夹具 Run 满了）时写的错误码。
     *
     * <p>这类结论是「这次验收说不下去了」，不是「再等等就会好」：推后重试只会一轮一轮地重来，
     * 永远不给这条成员一个结论。按失败收尾、原因照实写，人和验收证据当场看得见。</p>
     */
    private static final String POLICY_UNREADABLE = "acceptance_fixture_policy_unreadable";
    /**
     * 被夹具压住的成员，下一次查询时间往前推多少。
     *
     * <p>比一轮的轮询间隔长：压住的成员每一轮都会被扫到，推得太短会让一批被压住的成员把每一轮的
     * 扫描名额占满，同一批里别的 Run 的成员就排不上（扫描按下次查询时间排序取一批）。推后这么久
     * 的代价是放行之后最多等这么久才被接回来，验收看得见、几秒钟的延迟可以接受。</p>
     */
    private static final long HOLD_POLL_DELAY_MS = 5000L;
    /** 同一成员连续写库失败多少次后报警一次；超过后仍按最大退避重试，但不再重复报警。 */
    private static final int MAX_CONSECUTIVE_WRITE_FAILURES = 20;

    private final WaitGroupStore waitGroupStore;
    private final RunOwnershipGateway ownership;
    private final NodeWorkItemStore nodeWorkItemStore;
    private final PythonSandboxService sandboxService;
    private final PythonSandboxTools pythonSandboxTools;
    private final WaitMemberSettlement settlement;
    private final DualPoolRecoveryDispatcher recoveryDispatcher;
    private final ObjectMapper objectMapper;
    private final ToolResultRecordedEventPublisher resultEventPublisher;
    /** 每轮读一次的参数：批次、退避与最多翻几步都允许在运行期改，改完下一轮生效。 */
    private final DualPoolSchedulerSettings settings;
    /** 最近一次构造退避用的初值与上限；配置变了就按新值重建，不用重启。 */
    private volatile RecoveryBackoff backoff;
    private volatile long backoffBaseMs;
    private volatile long backoffMaxMs;
    private final int maxMemberResultChars;
    private final long pollIntervalMs;
    /**
     * 结果放行策略扩展：普通构建里对所有 Run 都返回空，成员照原来的方式立刻收尾。
     */
    @Autowired(required = false)
    private ReleasePolicyExtension releasePolicyExtension = ReleasePolicyExtension.NONE;

    /** 每压住一轮记一次（同一条成员被压住多轮就记多笔），不是「压住过几条成员」。 */
    private final AtomicLong holdPushes = new AtomicLong();
    private final AtomicLong releasedOnHoldTimeout = new AtomicLong();
    private final AtomicLong designatedFailures = new AtomicLong();
    private final AtomicLong policyRefusals = new AtomicLong();
    /**
     * 连续写库失败的成员与次数。写不进数据库的失败（例如工具输出含 PostgreSQL 拒收的字符）
     * 不会自己变好；连续失败达到上限时保持成员原状态并报警，让人看见，而不是每轮安静重试。
     */
    private final Map<String, Integer> consecutiveWriteFailures = new ConcurrentHashMap<>();

    private final AtomicLong rounds = new AtomicLong();
    private final AtomicLong scanned = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong deferred = new AtomicLong();
    private final AtomicLong duplicates = new AtomicLong();
    private final AtomicLong isolated = new AtomicLong();
    private final AtomicLong wakeups = new AtomicLong();
    private final AtomicLong settlementFailures = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    public WaitMemberResultReceiver(
            WaitGroupStore waitGroupStore, RunOwnershipGateway ownership, NodeWorkItemStore nodeWorkItemStore,
            PythonSandboxService sandboxService, PythonSandboxTools pythonSandboxTools,
            WaitMemberSettlement settlement, DualPoolRecoveryDispatcher recoveryDispatcher, ObjectMapper objectMapper,
            DualPoolSchedulerSettings settings, int maxMemberResultChars, long pollIntervalMs,
            FrozenEffectiveSettings frozenEffectiveSettings) {
        this(waitGroupStore, ownership, nodeWorkItemStore, sandboxService, pythonSandboxTools, settlement,
                recoveryDispatcher, objectMapper, settings, maxMemberResultChars, pollIntervalMs,
                frozenEffectiveSettings, null);
    }

    @Autowired
    public WaitMemberResultReceiver(
            WaitGroupStore waitGroupStore,
            RunOwnershipGateway ownership,
            NodeWorkItemStore nodeWorkItemStore,
            PythonSandboxService sandboxService,
            PythonSandboxTools pythonSandboxTools,
            WaitMemberSettlement settlement,
            DualPoolRecoveryDispatcher recoveryDispatcher,
            ObjectMapper objectMapper,
            DualPoolSchedulerSettings settings,
            @Value("${agent.langchain.dual-pool.wait-group.max-member-result-chars:1048576}")
            int maxMemberResultChars,
            @Value("${agent.langchain.wait-member.receiver.poll-interval-ms:1000}") long pollIntervalMs,
            FrozenEffectiveSettings frozenEffectiveSettings,
            ToolResultRecordedEventPublisher resultEventPublisher) {
        this.waitGroupStore = waitGroupStore;
        this.ownership = ownership;
        this.nodeWorkItemStore = nodeWorkItemStore;
        this.sandboxService = sandboxService;
        this.pythonSandboxTools = pythonSandboxTools;
        this.settlement = settlement;
        this.recoveryDispatcher = recoveryDispatcher;
        this.objectMapper = objectMapper;
        this.resultEventPublisher = resultEventPublisher;
        this.settings = settings;
        this.maxMemberResultChars = Math.max(1, maxMemberResultChars);
        this.pollIntervalMs = Math.max(1L, pollIntervalMs);
        // 登记归一化之后真正在用的值；轮询间隔与 @Scheduled 上那个属性名在启动时各解析一次，
        // 取到的是同一个数。
        String component = "WaitMemberResultReceiver";
        frozenEffectiveSettings.register(DualPoolSchedulerSettings.KEY_WAIT_GROUP_MAX_MEMBER_RESULT_CHARS,
                component, this.maxMemberResultChars);
        frozenEffectiveSettings.register(DualPoolSchedulerSettings.KEY_MEMBER_RECEIVER_POLL_INTERVAL_MS,
                component, this.pollIntervalMs);
    }

    /** 退避参数按当前配置取；配置改了就用新值重建一个，读数与推后用的是同一个。 */
    private RecoveryBackoff backoff() {
        // 初值与上限从同一份解析结果里取：热更新落在两次读之间也不会拼出谁都没配过的组合。
        DualPoolSchedulerSettings.RoundSettings round = settings.round();
        long base = round.memberReceiverBackoffBaseMs().longValue();
        long max = round.memberReceiverBackoffMaxMs().longValue();
        RecoveryBackoff current = backoff;
        if (current == null || base != backoffBaseMs || max != backoffMaxMs) {
            current = new RecoveryBackoff(Duration.ofMillis(base), Duration.ofMillis(max));
            backoff = current;
            backoffBaseMs = base;
            backoffMaxMs = max;
        }
        return current;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private ToolJobDispatchStore queryAdmission;

    /** 周期接结果：按成员行的下次查询时间取一批到点的成员。 */
    @Scheduled(fixedDelayString = "${agent.langchain.wait-member.receiver.poll-interval-ms:1000}")
    public void pollDueMembers() {
        safeRound();
    }

    /** 一轮；出错只记日志，不带走调度线程。返回这一轮处理过的成员数。 */
    public int safeRound() {
        try {
            return round();
        } catch (RuntimeException e) {
            failures.incrementAndGet();
            log.error("等待成员结果接收这一轮失败，下一轮接着来: reason={}", e.getMessage(), e);
            return 0;
        }
    }

    /** 取一批到点的成员，逐个接结果。 */
    public int round() {
        rounds.incrementAndGet();
        OffsetDateTime now = OffsetDateTime.now();
        DeploymentIdentity deployment = ownership.requireIdentity();
        List<WaitMember> due = waitGroupStore.scanDueMembers(deployment.deploymentId(),
                settings.processLaneTag(), now,
                settings.memberReceiverBatchSize().intValue());
        scanned.addAndGet(due.size());
        int handled = 0;
        for (WaitMember member : due) {
            try {
                AgentRun run = ownership.findOwnedRun(member.getRunId());
                if (run == null) {
                    continue;
                }
                LaneScopeGateway.wrap(run, () -> collect(member, now, run)).run();
                handled++;
                consecutiveWriteFailures.remove(memberKey(member));
            } catch (RuntimeException e) {
                // 一个成员上的意外不带走这一批：推后它、记一笔，别的成员照旧。
                failures.incrementAndGet();
                log.error("接这个成员的结果时出错，推后下一轮再问: group={} member={} reason={}",
                        member.getGroupId(), member.getMemberIdentity(), e.getMessage(), e);
                recordWriteFailure(member, e);
                defer(member, now, "unexpected_error");
            }
        }
        return handled;
    }

    /** 一个成员：核对归属、问一次外部作业、按结论写终态或推后。 */
    private void collect(WaitMember member, OffsetDateTime now, AgentRun run) {
        if (member.stateEnum() != WaitMemberState.RUNNING) {
            return;
        }
        Optional<WaitMemberDispatchProof> proofOpt =
                WaitMemberDispatchProof.fromJson(objectMapper, member.getDispatchProofJson());
        if (proofOpt.isEmpty()) {
            // 没有可用证明就不许猜：既不知道问哪个作业，也不许释放名额。
            isolate(member, now, "dispatch_proof_unreadable");
            return;
        }
        WaitMemberDispatchProof proof = proofOpt.get();
        var savedBlock = WaitMemberTerminalBlock.read(objectMapper, member);
        if (savedBlock != null) {
            finishBlockedMember(member, run, proof, savedBlock);
            return;
        }

        if (run.getStatus() != AgentRunStatus.EXECUTING) {
            // Run 不在执行中：取消、暂停、终态都由它们自己的路径收尾，这里不动它。
            isolate(member, now, "run_not_executing:" + run.getStatus());
            return;
        }
        SchedulerVersion version;
        try {
            version = SchedulerVersion.fromWire(run.getSchedulerVersion());
        } catch (RuntimeException e) {
            isolate(member, now, "unknown_scheduler_version");
            return;
        }
        if (!version.usesWaitGroups()) {
            isolate(member, now, "version_without_wait_groups");
            return;
        }

        WaitGroup group = waitGroupStore.findGroup(member.getGroupId()).orElse(null);
        if (group == null) {
            isolate(member, now, "group_missing");
            return;
        }
        NodeWorkItem segment = nodeWorkItemStore.findByIdentity(new NodeWorkItemIdentity(
                group.getRunId(), group.getPlanGeneration(), group.getNodeId(),
                group.getNodeAttempt(), group.getSegmentSequence())).orElse(null);
        if (segment == null || segment.getContextVersion() == null) {
            // 找不到这一段（或者它没有上下文版本）就没法核对归属，补齐之前不动成员。
            isolate(member, now, "segment_missing");
            return;
        }

        // 验收夹具的放行策略：被压住的成员这一轮不去接结果，放行点被控制面标成已放行之后才继续。
        // 放在问沙箱之前，免得压住的每一轮都去拉一次已经有结论的结果。
        RunReleasePolicy releasePolicy = null;
        ReleaseDecision decision = null;
        ReleaseMemberFacts memberFacts = null;
        List<ReleaseMemberFacts> groupMemberFacts = List.of();
        try {
            releasePolicy = releasePolicyExtension.forRun(run).orElse(null);
            if (releasePolicy != null) {
                List<WaitMember> groupMembers = waitGroupStore.listMembers(group.getId());
                memberFacts = memberFacts(group, member);
                groupMemberFacts = groupFacts(group, groupMembers);
                decision = releasePolicy.decideMember(memberFacts, groupMemberFacts);
                if (decision.hold()) {
                    if (decision.holdPushed()) {
                        holdPushes.incrementAndGet();
                    }
                    return;
                }
            }
        } catch (ReleasePolicyUnavailableException e) {
            // 策略读不出来：这条成员按失败收尾，原因写成夹具这一侧给的错误码。**照样走正常那条路**，
            // 先问沙箱拿到真实终态、把名额与用量收干净，再落失败——绕开真实终态收尾会让已经派发的
            // 名额永远还回去，这条成员也就永远停在这里。
            decision = ReleaseDecision.refuse(POLICY_UNREADABLE, e.getMessage());
            log.warn("夹具这一侧读不出来，这条成员按失败收尾：group={} member={} 原因={}",
                    group.getId(), memberKey(member), e.getMessage());
        }

        if (proof.workspaceRefused()) {
            finishWorkspaceRefusal(member, group, segment, run, proof, now);
            return;
        }

        String taskId = proof.taskId();
        if (taskId == null) {
            TaskLookup lookup = lookupByOperation(proof);
            if (lookup.taskId() == null) {
                if (lookup.notFound()) {
                    if (WaitMemberDurableRequestResolver.hasValidRequest(proof)) {
                        // 新版证明已经在首次 RPC 前保存完整请求。按原编号再查并原样重发，
                        // 不能因为当前未找到就抢先写取消墓碑。
                        WaitMemberDurableRequestResolver.Resolution resolution =
                                WaitMemberDurableRequestResolver.resolveOutcome(proof, sandboxService,
                                        () -> renewQueryReplayClaim(member, group, run, proof));
                        if (resolution.workspaceRefusalCode() != null) {
                            WaitMemberDispatchProof refused = proof.withWorkspaceRefusal(
                                    resolution.workspaceRefusalCode());
                            if (waitGroupStore.recordMemberWorkspaceRefusal(
                                    member.getGroupId(), member.getMemberIdentity(),
                                    proof.operationId(), proof.requestFingerprint(),
                                    refused.toJson(objectMapper))) {
                                finishWorkspaceRefusal(member, group, segment, run, refused, now);
                            } else {
                                defer(member, now, "workspace_refusal_persist_unavailable");
                            }
                            return;
                        }
                        taskId = resolution.taskId();
                        if (taskId == null) {
                            defer(member, now, "durable_replay_unavailable");
                            return;
                        }
                    } else {
                        // 旧版或损坏的请求无法重放；先写持久取消墓碑，
                        // 再确认相同操作身份，才能排除迟到创建。
                        taskId = tombstoneAbsentOperation(member, proof);
                        if (taskId == null) {
                            defer(member, now, "cancel_tombstone_unavailable");
                            return;
                        }
                    }
                } else {
                    defer(member, now, "task_lookup_unavailable");
                    return;
                }
            } else {
                taskId = lookup.taskId();
            }
        }

        TaskStatusResponse status = queryStatus(taskId);
        if (status == null) {
            defer(member, now, "status_unavailable");
            return;
        }
        String statusName = status.getStatus();
        if (!terminal(statusName)) {
            defer(member, now, "still_running:" + statusName);
            return;
        }
        TaskResultResponse result = fetchResult(taskId, member.getRunId(), statusName);
        if (result == null) {
            defer(member, now, "result_unavailable");
            return;
        }
        finish(member, group, segment, run, proof,
                new Terminal(taskId, statusName, result, status.getFinishedAt()),
                releasePolicy, decision, memberFacts, groupMemberFacts);
    }

    private boolean renewQueryReplayClaim(WaitMember member, WaitGroup group, AgentRun run,
                                           WaitMemberDispatchProof proof) {
        if (!ToolJobAnchor.EXECUTE_QUERY_TOOL.equals(member.getToolName())) {
            return true;
        }
        if (queryAdmission == null) {
            log.warn("查询原请求尚未重新准入：member={} code=query_replay_admission_unavailable", member.getId());
            return false;
        }
        try {
            if (queryAdmission.renewExecuteQueryReplayClaim(member.getRunId(), member.getGroupId(),
                    member.getMemberIdentity(), proof.operationId(), proof.requestFingerprint(),
                    proof.createRequestJson(), group.getPlanGeneration(), run.getRunControlVersion())) {
                return true;
            }
            log.info("查询原请求尚未重新准入：member={} code=query_replay_claim_changed", member.getId());
        } catch (SessionQueryAdmissionException busy) {
            log.info("查询原请求尚未重新准入：member={} code={}", member.getId(), busy.code());
        }
        return false;
    }

    private void finishWorkspaceRefusal(WaitMember member, WaitGroup group,
                                        NodeWorkItem segment, AgentRun run,
                                        WaitMemberDispatchProof proof, OffsetDateTime now) {
        WaitMemberSettlement.Outcome settled = settlement.settleWorkspaceRefusal(member, proof);
        if (!settled.ok()) {
            settlementFailures.incrementAndGet();
            defer(member, now, "workspace_refusal_settlement:" + settled.reason());
            return;
        }
        String code = proof.workspaceRefusalCode();
        String resultJson = WaitMemberResultPayload.encodePrompt(objectMapper, member.getToolName(),
                member.getToolCallId(), false, PromptText.runtimeData("Python workspace rejected the task: " + code),
                Map.of("errorCode", code, "errorDetail", "Python workspace rejected the task: " + code,
                        "retryable", false), maxMemberResultChars);
        MemberCompletionResult result = persistMemberCompletion(new MemberCompletionRequest(
                member.getGroupId(), member.getMemberIdentity(), WaitMemberState.FAILED,
                resultJson, member.getExternalOperationId(), group.getPlanGeneration(),
                segment.getContextVersion(), run.getRunControlVersion()), member, "");
        if (!result.applied()) {
            duplicates.incrementAndGet();
            return;
        }
        publishRecordedResult(member, run);
        completed.incrementAndGet();
        if (result.groupBecameReady()) {
            recoveryDispatcher.wake(result.notificationId());
            wakeups.incrementAndGet();
        }
    }

    /**
     * 一条被压住的成员在计时表里的键。
     *
     * <p>成员身份按现有合同只在同一个等待组内唯一，所以键要带上组：不同 Run、不同等待组复用同一个
     * 工具调用编号时，只用成员身份做键会让两条成员的计时互相覆盖或互相删掉，兜底放行就会提前或延后。</p>
     */
    private static String memberKey(WaitMember member) {
        return member.getGroupId() + "|" + member.getMemberIdentity();
    }

    /** 一条已落库成员在放行策略眼里的样子：组一级的身份来自等待组，成员一级来自成员记录。 */
    private static ReleaseMemberFacts memberFacts(WaitGroup group, WaitMember member) {
        return new ReleaseMemberFacts(member.getGroupId(), member.getMemberIdentity(),
                group.getPlanGeneration(), group.getNodeId(), group.getNodeAttempt(),
                group.getSegmentSequence(), group.getModelTurn(), member.getMemberSeq(),
                member.getToolCallId(), member.getExternalOperationId(), member.getToolName(),
                null, member.stateEnum().name(), member.terminal(), true);
    }

    /** 这个等待组里的成员在放行策略眼里的样子。 */
    private static List<ReleaseMemberFacts> groupFacts(WaitGroup group, List<WaitMember> members) {
        List<ReleaseMemberFacts> facts = new ArrayList<>(members.size());
        for (WaitMember member : members) {
            facts.add(memberFacts(group, member));
        }
        return List.copyOf(facts);
    }

    /** Run 走到终态：放掉这条 Run 的策略会话与进程内状态。 */
    @EventListener
    public void onRunFinalized(AgentRunFinalizedEvent event) {
        if (event == null) {
            return;
        }
        releasePolicyExtension.onRunFinalized(event.runId());
    }

    /**
     * 写成员终态并把放行交给恢复分发器。
     *
     * <p>三种「按失败记」的来源有先后：{@code refusal}（夹具策略拒绝，例如点名了组里没有的成员）
     * 优先，其次是夹具点名按失败收尾，最后才是沙箱自己给的失败。夹具点名的是「这次调用按失败算」，
     * 而这条成员本来就已经失败时留真实原因、把夹具那句另记一处——把真因覆盖掉，排查时会误以为是
     * 夹具把它弄失败的。</p>
     *
     * <p>用量记录按沙箱自己的终态写（见 {@link WaitMemberSettlement#settle}）：夹具点名失败只是
     * 验收要看的结果，这一次外部调用真的发生过、真的占了名额，账要照实记。</p>
     */
    private void finish(WaitMember member,
                        WaitGroup group,
                        NodeWorkItem segment,
                        AgentRun run,
                        WaitMemberDispatchProof proof,
                        Terminal terminal,
                        RunReleasePolicy releasePolicy,
                        ReleaseDecision decision,
                        ReleaseMemberFacts memberFacts,
                        List<ReleaseMemberFacts> groupMemberFacts) {
        String refusalCode = decision != null && decision.refused() ? decision.refusalCode() : null;
        String refusalDetail = decision != null && decision.refused() ? decision.refusalDetail() : null;
        SandboxJobAdapters adapters = SandboxJobAdapterRegistry.find(member.getToolName())
                .orElseThrow(() -> new IllegalStateException("Sandbox result adapter is unavailable: "
                        + member.getToolName()));
        // 两种工具共用已核验的 Python 沙箱协议；业务解释由成员工具自己的适配器负责。
        var terminalView = new PythonSandboxJobRunnerAdapter(sandboxService, null)
                .toTerminalView(terminal.result(), terminal.statusName());
        SandboxJobResultAdapter.ResolvedPromptResult resolved;
        try (var context = BackgroundPromptContext.open(run, group.getNodeId(), null, member.getToolCallId())) {
            resolved = adapters.resolveTerminalText(
                    new SandboxJobAdapters.TerminalContext(member.getRunId(), run.getUserId(),
                            group.getNodeId(), member.getToolCallId()), terminalView);
        } catch (RuntimeException failure) {
            var blocked = ModelSendBlocks.find(failure).orElse(null);
            if (blocked == null) throw failure;
            String captured = WaitMemberTerminalBlock.capture(objectMapper, member.getDispatchProofJson(), blocked,
                    member.getRunId(), terminal.statusName(), terminal.result(), terminal.finishedAt());
            if (!waitGroupStore.recordMemberTerminalBlock(member.getGroupId(), member.getMemberIdentity(),
                    member.getExternalOperationId(), member.getDispatchProofJson(), captured)) {
                defer(member, OffsetDateTime.now(), "terminal_block_cas_changed");
                return;
            }
            member.setDispatchProofJson(captured);
            finishBlockedMember(member, run, proof, WaitMemberTerminalBlock.read(objectMapper, member));
            return;
        }
        // 保存时保留其他接收线程已经记录的发送阻止原因。
        WaitMember current = waitGroupStore.findMemberByOperation(member.getRunId(), member.getExternalOperationId()).orElse(member);
        var saved = WaitMemberTerminalBlock.read(objectMapper, current);
        if (saved != null) {
            finishBlockedMember(current, run, proof, saved);
            return;
        }
        String output = resolved.output().text();
        // 结果太大时载荷会把它改写成失败：成员行也跟着落失败，两处结论必须一致。
        boolean oversized = WaitMemberResultPayload.tooLarge(output, maxMemberResultChars);
        boolean success = resolved.success() && !oversized;
        String failureCode = oversized ? WaitMemberResultPayload.TOO_LARGE : resolved.errorCode();
        boolean failedAlready = !success;
        boolean designatedApplied = false;
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("taskId", terminal.taskId());
        String designatedCode = decision == null ? null : decision.designatedFailureCode();
        String designated = decision == null ? null : decision.designatedFailureDetail();
        if (refusalCode != null) {
            success = false;
            extra.put("errorCode", refusalCode);
            extra.put("errorDetail", refusalDetail);
        } else if (designated != null) {
            // 夹具点名这条成员按失败收尾：照常走失败路径（名额与用量照旧结算），
            // 已经把结果拿回来的话也把结果留在成员行里，失败原因单独写清楚。
            success = false;
            designatedApplied = true;
            if (failedAlready) {
                extra.put("errorCode", failureCode);
                extra.put("designatedFailure", designated);
            } else {
                extra.put("errorCode", designatedCode);
                extra.put("errorDetail", designated);
            }
        } else if (failedAlready) {
            extra.put("errorCode", failureCode);
        }
        String resultJson = WaitMemberResultPayload.encodePrompt(objectMapper, member.getToolName(),
                member.getToolCallId(), success, resolved.output(), extra, maxMemberResultChars);

        // 先把这次后台作业的账收干净再写成员终态：名额还回去、用量记下来。收尾没成时这条成员
        // 保持执行中，下一轮拿同一份证明重来（两步都是幂等的），绝不出现「成员已经落终态、
        // 名额还挂在账上」这种没人会再回来处理的状态。
        WaitMemberSettlement.Outcome settled = settlement.settlePrompt(member, proof,
                terminal.statusName(), terminal.result(), resolved, terminal.finishedAt());
        if (!settled.ok()) {
            settlementFailures.incrementAndGet();
            log.warn("成员的结果已经拿到，但名额与用量还没收干净，先把这条成员推后：member={} reason={}",
                    member.getMemberIdentity(), settled.reason());
            defer(member, OffsetDateTime.now(), "settlement:" + settled.reason());
            return;
        }

        MemberCompletionResult result = persistMemberCompletion(new MemberCompletionRequest(
                member.getGroupId(),
                member.getMemberIdentity(),
                success ? WaitMemberState.SUCCEEDED : WaitMemberState.FAILED,
                resultJson,
                member.getExternalOperationId(),
                group.getPlanGeneration(),
                segment.getContextVersion(),
                run.getRunControlVersion()), member, terminal.taskId());
        if (!result.applied()) {
            // 已经被别人写过（重复上报、或者这条成员已经落过终态）：不重复放行下一段。
            duplicates.incrementAndGet();
            log.info("这个成员的结果没有写进去（多半已经落过终态）：group={} member={}",
                    member.getGroupId(), member.getMemberIdentity());
            return;
        }
        publishRecordedResult(member, run);
        completed.incrementAndGet();
        // 策略定下的事到这里才真的发生过一次：决策处计数会把收尾失败后的重试也记成新的一次。
        if (refusalCode != null) {
            policyRefusals.incrementAndGet();
        }
        if (decision != null && decision.holdTimeoutReleased()) {
            releasedOnHoldTimeout.incrementAndGet();
        }
        if (designatedApplied) {
            designatedFailures.incrementAndGet();
            // 指定失败的终态真的写进去了：这一刻才算「这条规则的动作落到了点名的成员身上」。
            if (releasePolicy != null && memberFacts != null) {
                releasePolicy.recordDesignatedFailureApplied(memberFacts, groupMemberFacts);
            }
        }
        log.info("等待成员结果已接回：group={} member={} seq={} state={} 报告={}",
                member.getGroupId(), member.getMemberIdentity(), member.getMemberSeq(),
                result.memberState(), terminal.describe());
        if (result.groupBecameReady()) {
            // 组齐备了：叫一次恢复分发器，让它尽快把下一段放出去。提醒丢了也不要紧，
            // 它自己的周期补扫与启动扫描会按数据库把这条通知重新发现。
            recoveryDispatcher.wake(result.notificationId());
            wakeups.incrementAndGet();
        }
    }

    private void publishRecordedResult(WaitMember member, AgentRun run) {
        if (resultEventPublisher == null) {
            return;
        }
        try {
            resultEventPublisher.publishMemberAfterCommit(run.getId(), run.getUserId(),
                    member.getGroupId(), member.getMemberIdentity());
        } catch (Exception failure) {
            // 展示通知不改变已保存的结果，也不影响原有组齐备唤醒。
            log.warn("成员展示通知未保存: runId={} memberId={} exception={}",
                    run.getId(), member.getId(), failure.getClass().getSimpleName());
        }
    }

    /**
     * 按工具原文写入成员终态。
     *
     * <p>写不进去就向外抛出，由工作项的租约与领取轮次决定下一次重试；不再用短失败载荷改写
     * 一次已经成功的结果——那会把成功改写成失败，是这一步要消除的旧兜底。</p>
     */
    private MemberCompletionResult persistMemberCompletion(MemberCompletionRequest request, WaitMember member,
                                                           String taskId) {
        try {
            return waitGroupStore.completeMember(request);
        } catch (RuntimeException e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            throw e;
        }
    }

    /** 到点的成员还没结论：按退避推后下次查询时间。 */
    private void finishBlockedMember(WaitMember member, AgentRun run, WaitMemberDispatchProof proof,
                                     WaitMemberTerminalBlock.Saved saved) {
        WaitMemberSettlement.Outcome settled = settlement.settleBlocked(member, proof, saved.status(),
                saved.result(), saved.finishedAt(), saved.blocked());
        if (!settled.ok()) {
            defer(member, OffsetDateTime.now(), "blocked_terminal_settlement:" + settled.reason());
            return;
        }
        // 暂停只允许清理，恢复工作仍受原有运行状态与版本守卫控制。
        if (run.getStatus() != AgentRunStatus.EXECUTING) {
            defer(member, OffsetDateTime.now(), "blocked_terminal_cleanup_done");
            return;
        }
        WaitGroup group = waitGroupStore.findGroup(member.getGroupId()).orElse(null);
        if (group == null) return;
        NodeWorkItem segment = nodeWorkItemStore.findByIdentity(new NodeWorkItemIdentity(
                group.getRunId(), group.getPlanGeneration(), group.getNodeId(),
                group.getNodeAttempt(), group.getSegmentSequence())).orElse(null);
        if (segment == null || segment.getContextVersion() == null) return;
        Map<String, Object> metadata = new LinkedHashMap<>(ModelSendBlocks.failureMetadata(saved.blocked()));
        metadata.put("errorCode", saved.blocked().code());
        metadata.put("errorDetail", saved.blocked().reason());
        String payload = WaitMemberResultPayload.encode(objectMapper, member.getToolName(),
                member.getToolCallId(), false, "", metadata, maxMemberResultChars);
        MemberCompletionResult completed = persistMemberCompletion(new MemberCompletionRequest(
                member.getGroupId(), member.getMemberIdentity(), WaitMemberState.FAILED, payload,
                member.getExternalOperationId(), group.getPlanGeneration(), segment.getContextVersion(),
                run.getRunControlVersion()), member, saved.result().getTaskId());
        if (completed.applied()) {
            publishRecordedResult(member, run);
            if (completed.notificationId() != null) {
                recoveryDispatcher.wake(completed.notificationId());
            }
        }
    }

    /**
     * 记一次连续写库失败；达到上限时报警一次。
     *
     * <p>只报警、不改成员状态：结果写不进去时最安全的做法是保持原状态等修复后重试，
     * 报警让人知道这条成员一直没落库。成员恢复或离开扫描后计数会清掉。</p>
     */
    private void recordWriteFailure(WaitMember member, RuntimeException failure) {
        if (consecutiveWriteFailures.size() > 4096) {
            // 安全阀：异常情况下不清会一直涨；清空只会让报警晚一点出现，不影响数据。
            consecutiveWriteFailures.clear();
        }
        String key = memberKey(member);
        int count = consecutiveWriteFailures.merge(key, 1, Integer::sum);
        if (count == MAX_CONSECUTIVE_WRITE_FAILURES) {
            log.error("成员结果连续 {} 次写库失败，保持原状态并报警: group={} member={} reason={}",
                    count, member.getGroupId(), member.getMemberIdentity(), failure.getMessage(), failure);
        }
    }

    private void defer(WaitMember member, OffsetDateTime now, String reason) {
        long memberId = member.getId() == null ? 0L : member.getId();
        OffsetDateTime nextVisibleAt = backoff().nextVisibleAt(now, memberId, member.getCreatedAt());
        boolean pushed = waitGroupStore.rescheduleMember(member.getGroupId(), member.getMemberIdentity(),
                nextVisibleAt, settings.memberReceiverMaxBackoffStep().intValue());
        deferred.incrementAndGet();
        if (pushed) {
            log.debug("成员结果这一轮还没结论，推后到 {}：group={} member={} reason={}",
                    nextVisibleAt, member.getGroupId(), member.getMemberIdentity(), reason);
        } else {
            log.debug("成员已经不是执行中，推后不生效（多半刚落了终态）：group={} member={} reason={}",
                    member.getGroupId(), member.getMemberIdentity(), reason);
        }
    }

    /** 说不清归属或者拿不到证明：不动它，只留一条能查的记录，并把它推远一点，别每一轮都来问。 */
    private void isolate(WaitMember member, OffsetDateTime now, String reason) {
        isolated.incrementAndGet();
        log.warn("这条等待成员没法核对归属，先不接它的结果：group={} member={} reason={}",
                member.getGroupId(), member.getMemberIdentity(), reason);
        // 这一轮没走到放行判断，压住计时就不会自己清；Run 被取消、组没了的成员以后也不会再进扫描，
        // 留着只会让「当前被压住几条」这个读数一直虚高，所以在隔离这一步也清一次。
        releasePolicyExtension.forgetMember(member.getRunId(), member.getGroupId(), member.getMemberIdentity());
        defer(member, now, reason);
    }

    /** 按外部作业身份回查沙箱任务号：三种结论分开，只有权威的「没建出来」才当失败。 */
    private TaskLookup lookupByOperation(WaitMemberDispatchProof proof) {
        String operationId = proof.operationId();
        try {
            GetTaskByOperationIdResponse lookup = sandboxService.getTaskByOperationId(
                    GetTaskByOperationIdRequest.newBuilder().setOperationId(operationId).build());
            if (lookup == null || lookup.hasErrorDetail() || !lookup.getError().isBlank()) {
                return new TaskLookup(null, false);
            }
            if (lookup.getFound()) {
                if (lookup.getTaskId().isBlank()
                        || !proof.requestFingerprint().equals(lookup.getRequestFingerprint())) {
                    log.error("按外部作业身份回查的 Sandbox 身份不一致：operationId={}", operationId);
                    return new TaskLookup(null, false);
                }
                return new TaskLookup(lookup.getTaskId(), false);
            }
            // Sandbox 合同只把 found=false、无 errorDetail、无错误文本认作权威不存在。
            // found=false 却带任务身份是矛盾响应，不能据此归还容量。
            return new TaskLookup(null, lookup.getTaskId().isBlank()
                    && lookup.getRequestFingerprint().isBlank());
        } catch (Exception e) {
            log.warn("按外部作业身份回查沙箱任务暂时不可用：operationId={} reason={}",
                    operationId, e.getMessage());
            return new TaskLookup(null, false);
        }
    }

    private String tombstoneAbsentOperation(WaitMember member, WaitMemberDispatchProof proof) {
        if (member.getId() == null) return null;
        try {
            CancelTaskResponse cancel = sandboxService.cancelTask(CancelTaskRequest.newBuilder()
                    .setByOperation(OperationCancelTarget.newBuilder()
                            .setOperationId(proof.operationId())
                            .setRequestFingerprint(proof.requestFingerprint()))
                    .setCancelRequestId("wait-member-" + member.getId())
                    .setReason("CREATE_RESULT_UNCERTAIN")
                    .build());
            if (cancel == null || cancel.hasErrorDetail() || !cancel.getError().isBlank()
                    || cancel.getOutcome() == CancelOutcome.NOT_FOUND
                    || cancel.getOutcome() == CancelOutcome.CANCEL_OUTCOME_UNSPECIFIED
                    || cancel.getTaskId().isBlank()) return null;
            TaskLookup verified = lookupByOperation(proof);
            return cancel.getTaskId().equals(verified.taskId()) ? verified.taskId() : null;
        } catch (RuntimeException e) {
            log.warn("创建结果不确定时写 Sandbox 取消墓碑失败：member={} reason={}",
                    member.getId(), e.getMessage());
            return null;
        }
    }

    private TaskStatusResponse queryStatus(String taskId) {
        try {
            return sandboxService.getTaskStatus(
                    GetTaskStatusRequest.newBuilder().setTaskId(taskId).build());
        } catch (Exception e) {
            log.warn("查沙箱任务状态暂时不可用：taskId={} reason={}", taskId, e.getMessage());
            return null;
        }
    }

    private TaskResultResponse fetchResult(String taskId, String runId, String expectedStatus) {
        try {
            // 只在已知终态后拉结果，减少大响应。校验器核对任务号与终态，错配的结果不往成员行里写。
            TaskResultResponse resp = sandboxService.getTaskResult(
                    GetTaskResultRequest.newBuilder().setTaskId(taskId).build());
            return ToolJobResultValidator.validate(taskId, runId, resp, expectedStatus);
        } catch (Exception e) {
            log.warn("拉沙箱任务结果失败：taskId={} reason={}", taskId, e.getMessage());
            return null;
        }
    }

    private static boolean terminal(String statusName) {
        return SUCCEEDED.equals(statusName) || "FAILED".equals(statusName)
                || CANCELED.equals(statusName) || RESULT_LOST.equals(statusName);
    }

    /** 一次已经确认终态的外部作业：任务号、终态名和结果体。 */
    private record Terminal(String taskId, String statusName, TaskResultResponse result,
                            String finishedAt) {
        private String describe() {
            return "task=" + taskId + " status=" + statusName;
        }
    }

    /** 按外部作业身份回查的三种结论：taskId、权威「没建出来」、暂时问不到。 */
    private record TaskLookup(String taskId, boolean notFound) {
    }

    /** 结果接收的读数：收了多少轮、问到多少成员、接回多少、推后多少、隔离多少。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("waitMemberReceiverRounds", rounds.get());
        snapshot.put("waitMemberReceiverScannedTotal", scanned.get());
        snapshot.put("waitMemberReceiverCompletedTotal", completed.get());
        snapshot.put("waitMemberReceiverDeferredTotal", deferred.get());
        snapshot.put("waitMemberReceiverDuplicateTotal", duplicates.get());
        snapshot.put("waitMemberReceiverIsolatedTotal", isolated.get());
        snapshot.put("waitMemberReceiverWakeupsTotal", wakeups.get());
        snapshot.put("waitMemberReceiverSettlementFailuresTotal", settlementFailures.get());
        snapshot.put("waitMemberReceiverFailuresTotal", failures.get());
        snapshot.put("waitMemberReceiverBatchSize", settings.memberReceiverBatchSize().value());
        snapshot.put("waitMemberReceiverPollIntervalMs", pollIntervalMs);
        snapshot.put("waitMemberReceiverBackoff", backoff().describe());
        snapshot.put("waitMemberReceiverHoldPushesTotal", holdPushes.get());
        snapshot.put("waitMemberReceiverHeldNow", releasePolicyExtension.heldMemberCount());
        snapshot.put("waitMemberReceiverReleasedOnHoldTimeoutTotal", releasedOnHoldTimeout.get());
        snapshot.put("waitMemberReceiverDesignatedFailuresTotal", designatedFailures.get());
        snapshot.put("waitMemberReceiverPolicyRefusalsTotal", policyRefusals.get());
        return snapshot;
    }
}
