package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservation;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservationState;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.gateway.LaneScopeGateway;
import world.willfrog.agentlangchain.tools.DurableToolCallIds;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapterRegistry;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapters;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobQueryOutcome;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobQueryRequest;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobStopOutcome;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobStopRequest;

/**
 * 旧派发调用栈退出后，把创建前已落库、但还没记下 createTask 结果的成员接回。
 *
 * <p>新版成员证明带有完整创建请求，先按原操作号查询，未找到才原样重发。
 * 旧版证明没有完整参数，仍以固定取消身份在 Sandbox 建立同一 operationId 的持久墓碑，
 * 拦住旧 createTask 的迟到请求，再由普通结果接收器收到取消终态。
 * 所属运行必须属于当前进程的部署与泳道：扫描语句按这两项过滤运行主表，逐条恢复前再经
 * {@code ownership.findOwnedRun} 判一次，返回空就不恢复。只有该代 ACTIVE_NODE 额度已经归还
 * 时才发取消请求，归还在工作线程退出回执、对账器扫描、重排或接管这几条路径之后才可用。
 * 同一部署里的另一个副本因此也能接回原副本遗留的成员，不再要求领取者标签属于本容器。
 * RPC 结果不确定时保留 PENDING 和容量，下一轮使用相同 cancelRequestId 重试。</p>
 */
@Component
@Slf4j
public class PendingPythonMemberRecovery {
    private final WaitGroupStore groups;
    private final NodeWorkItemStore workItems;
    private final ObjectMapper objectMapper;
    private final RunOwnershipGateway ownership;
    private long scanCursor;

    @Autowired
    private ToolJobDispatchStore queryAdmission;

    @Autowired
    public PendingPythonMemberRecovery(WaitGroupStore groups, NodeWorkItemStore workItems,
                                       ObjectMapper objectMapper,
                                       RunOwnershipGateway ownership) {
        this.groups = groups;
        this.workItems = workItems;
        this.objectMapper = objectMapper;
        this.ownership = ownership;
    }

    @Scheduled(initialDelayString = "${agent.langchain.wait-member.pending-recovery-initial-ms:10000}",
            fixedDelayString = "${agent.langchain.wait-member.pending-recovery-interval-ms:30000}")
    public void reconcile() {
        var identity = ownership.requireIdentity();
        var candidates = groups.scanPendingPythonMembersWithProof(
                identity.deploymentId(), identity.laneTag(), scanCursor, 100);
        if (candidates.isEmpty()) {
            scanCursor = 0;
            return;
        }
        for (WaitMember member : candidates) {
            scanCursor = member.getId();
            try {
                var run = ownership.findOwnedRun(member.getRunId());
                if (run != null) {
                    LaneScopeGateway.wrap(run, () -> recover(member, run)).run();
                }
            } catch (RuntimeException e) {
                log.warn("待派发 Python 成员暂不能恢复：member={} reason={}", member.getId(), e.getMessage());
            }
        }
    }

    private void recover(WaitMember member, AgentRun run) {
        WaitMemberDispatchProof proof = WaitMemberDispatchProof.fromJson(
                objectMapper, member.getDispatchProofJson()).orElse(null);
        if (proof == null || proof.taskConfirmed() || member.getId() == null
                || member.getGroupId() == null || member.getToolCallId() == null
                || !proof.operationId().equals(member.getExternalOperationId())) {
            log.error("待派发 Python 成员的持久请求身份不完整：member={}", member.getId());
            return;
        }
        WaitGroup group = groups.findGroup(member.getGroupId()).orElse(null);
        if (group == null || !group.getRunId().equals(member.getRunId())) return;
        // 端口与请求适配器按成员自己携带的工具名取：这里不再认识具体是哪个沙箱工具。
        SandboxJobAdapters adapters = SandboxJobAdapterRegistry.find(member.getToolName()).orElse(null);
        SandboxJobPort port = adapters == null ? null : adapters.port();
        if (port == null || adapters.request() == null) {
            log.warn("待派发成员的沙箱作业端口没有登记：member={} tool={}",
                    member.getId(), member.getToolName());
            return;
        }
        String durableCallId = DurableToolCallIds.forTool(
                member.getToolName(), member.getToolCallId(), group.identity().segment());
        try {
            DataAnalysisReservation reservation = objectMapper.readValue(
                    proof.reservationJson(), DataAnalysisReservation.class);
            objectMapper.readValue(proof.estimateJson(), DataAnalysisEstimate.class);
            if (reservation.state() != DataAnalysisReservationState.PREPARING
                    || reservation.taskId() != null
                    || !reservation.operationId().equals(proof.operationId())
                    || !reservation.identity().runId().equals(member.getRunId())
                    || !reservation.identity().toolCallId().equals(durableCallId)) {
                log.error("待派发 Python 成员容量凭证身份不一致：member={}", member.getId());
                return;
            }
        } catch (Exception e) {
            log.error("待派发 Python 成员容量凭证不可读取：member={}", member.getId());
            return;
        }
        NodeWorkItem item = workItems.findByIdentity(group.identity().segment()).orElse(null);
        if (item == null || item.getId() == null || item.getClaimEpoch() == null
                || item.getClaimedBy() == null) return;
        // 「原派发调用栈已退出」由下面这条语句自己核对：领取者标签与领取代际必须还是读到的
        // 那一代，且该代 ACTIVE_NODE 额度已归还。不再按标签推断领取者在哪台机器上。
        if (!groups.safeToRecoverPendingPython(member.getId(), item.getId(),
                item.getClaimEpoch(), item.getClaimedBy(), proof.operationId(),
                proof.requestFingerprint())) return;

        if (proof.workspaceRefused()) {
            groups.recoverPendingPythonMember(member.getId(), item.getId(),
                    item.getClaimEpoch(), item.getClaimedBy(), proof.operationId(),
                    proof.requestFingerprint());
            return;
        }

        if (WaitMemberDurableRequestResolver.hasValidRequest(proof, adapters.request())) {
            WaitMemberDurableRequestResolver.Resolution resolution =
                    WaitMemberDurableRequestResolver.resolveOutcome(proof, port, adapters.request(),
                            () -> renewQueryReplayClaim(member, group, run, proof));
            if (resolution.workspaceRefusalCode() != null) {
                groups.recordMemberWorkspaceRefusal(member.getGroupId(), member.getMemberIdentity(),
                        proof.operationId(), proof.requestFingerprint(),
                        proof.withWorkspaceRefusal(resolution.workspaceRefusalCode()).toJson(objectMapper));
                return;
            }
            String recoveredTaskId = resolution.taskId();
            if (recoveredTaskId == null) {
                // 查询或重发结果不确定时保留 PENDING；下一轮仍先按同一操作号查询。
                return;
            }
            if (groups.recoverPendingPythonMember(member.getId(), item.getId(),
                    item.getClaimEpoch(), item.getClaimedBy(), proof.operationId(),
                    proof.requestFingerprint())) {
                log.info("已按原请求接回待派发 Python 成员：member={} task={}",
                        member.getId(), recoveredTaskId);
            }
            return;
        }

        // 旧版或损坏的完整请求无法重放。同一个成员 ID 始终使用同一取消身份。
        SandboxJobStopOutcome cancel = port.stop(SandboxJobStopRequest.byOperation(
                proof.operationId(), proof.requestFingerprint(),
                "wait-member-" + member.getId(), "DISPATCH_WORKER_EXITED"));
        if (!cancel.errorCategory().isEmpty() || !cancel.error().isBlank()
                || "NOT_FOUND".equals(cancel.outcomeName())
                || "CANCEL_OUTCOME_UNSPECIFIED".equals(cancel.outcomeName())
                || cancel.taskId().isBlank()) return;

        SandboxJobQueryOutcome lookup = port.query(
                SandboxJobQueryRequest.byOperationId(proof.operationId()));
        if (lookup.errorDetailPresent() || !lookup.error().isBlank()
                || !lookup.found() || !cancel.taskId().equals(lookup.taskId())
                || !proof.requestFingerprint().equals(lookup.requestFingerprint())) return;

        if (groups.recoverPendingPythonMember(member.getId(), item.getId(),
                item.getClaimEpoch(), item.getClaimedBy(), proof.operationId(),
                proof.requestFingerprint())) {
            log.info("已把旧进程遗留的待派发 Python 成员交给结果接收器：member={} task={}",
                    member.getId(), lookup.taskId());
        }
    }

    private boolean renewQueryReplayClaim(WaitMember member, WaitGroup group,
                                          AgentRun run,
                                          WaitMemberDispatchProof proof) {
        if (!ToolJobAnchor.EXECUTE_QUERY_TOOL.equals(member.getToolName())) {
            return true;
        }
        if (queryAdmission == null) return false;
        try {
            return queryAdmission.renewExecuteQueryReplayClaim(member.getRunId(), member.getGroupId(),
                    member.getMemberIdentity(), member.getToolName(),
                    proof.operationId(), proof.requestFingerprint(),
                    proof.createRequestJson(), group.getPlanGeneration(), run.getRunControlVersion());
        } catch (SessionQueryAdmissionException busy) {
            log.info("待派发查询继续保留原请求，下一轮重新准入：member={} code={}", member.getId(), busy.code());
            return false;
        }
    }

}
