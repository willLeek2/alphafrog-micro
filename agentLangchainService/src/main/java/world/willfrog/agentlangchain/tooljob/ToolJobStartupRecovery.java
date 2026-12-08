package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import world.willfrog.agent.platform.asynctask.AsyncToolTaskKind;
import world.willfrog.agent.platform.dataanalysis.*;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.tools.python.DataAnalysisCapacityProperties;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.tools.DurableToolCallIds;

import java.util.ArrayList;
import java.util.List;

/**
 * 服务启动后的容量账本恢复入口。
 *
 * <p>本次改造之后，长工具的派发事实只存在等待组成员与异步任务表里：没有请求快照的
 * PENDING 成员还没开始建外部任务，不占容量；有派发证明的未结清成员，按证明里的
 * 名额凭证重建容量账本。任何一条成员的证明读不出来，就不开放准入，避免漏算容量后
 * 超额放行。</p>
 *
 * <p>第一版的运行级锚点扫描、Redis 到期索引重建与恢复启动器随本次改造删除；轮询与
 * 结果接回由等待组成员存储、结果接收与恢复分发器各自负责。</p>
 *
 * <p>仅在 {@code agent.tool-job.durable-recovery-enabled=true} 时创建；默认关闭，
 * 服务重启后的遗留 Run 由工作台启动扫描处理。</p>
 */
@Service
@ConditionalOnProperty(name = "agent.tool-job.durable-recovery-enabled", havingValue = "true")
public class ToolJobStartupRecovery {

    private static final Logger log = LoggerFactory.getLogger(ToolJobStartupRecovery.class);

    private final DataAnalysisCapacityService capacityService;
    private final DataAnalysisCapacityProperties capacityProperties;
    private final RunOwnershipGateway ownershipGateway;
    private final WaitGroupStore waitGroupStore;
    private final ObjectMapper proofMapper = new ObjectMapper().findAndRegisterModules();

    @Autowired
    public ToolJobStartupRecovery(DataAnalysisCapacityService capacityService,
                                  DataAnalysisCapacityProperties capacityProperties,
                                  RunOwnershipGateway ownershipGateway,
                                  WaitGroupStore waitGroupStore) {
        this.capacityService = capacityService;
        this.capacityProperties = capacityProperties;
        this.ownershipGateway = ownershipGateway;
        this.waitGroupStore = waitGroupStore;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        // 等 Spring/Dubbo bean 全部 ready 后再访问数据库与 Sandbox。
        log.info("T3 startup recovery beginning");
        try {
            // 第一阶段恢复容量真相，决定 admission 能否从 RECOVERING 转 OPEN。
            if (!recoverCapacityLedger()) {
                log.error("T3 startup recovery stopped: capacity admission remains closed");
                return;
            }
            log.info("T3 startup recovery complete");
        } catch (Exception e) {
            log.error("T3 startup recovery failed", e);
        }
    }

    private boolean recoverCapacityLedger() {
        // durableReservations 会一次性提交给容量服务重建。
        List<DataAnalysisReservation> durableReservations = new ArrayList<>();
        // 无法解析/确认的成员证明必须隔离并阻止 admission 开放。
        List<String> quarantinedRuns = new ArrayList<>();

        appendUnresolvedWaitMemberReservations(durableReservations, quarantinedRuns);

        // 任一 reservation 无法证明时就拒绝开放准入，避免漏算容量后超额准入。
        if (!quarantinedRuns.isEmpty()) {
            log.error("CAPACITY QUARANTINE: {} member proof or scan error(s) — "
                    + "BLOCKING admission recovery to prevent over-admission. Identities: {}",
                    quarantinedRuns.size(), quarantinedRuns);
            // 保持 admission=RECOVERING，由运维处理隔离成员；不能部分恢复后开放。
            return false;
        }

        // 无隔离项时才按当前配置恢复账本并允许 RECOVERING→OPEN。
        int maxUnits = capacityProperties.getMaxUnits();
        int maxHeavyActive = capacityProperties.getMaxHeavyActive();
        DataAnalysisCapacityRecoveryReport report = capacityService.recover(
                durableReservations, maxUnits, maxHeavyActive);
        log.info("Capacity recovery: restored={} active={} heavyActive={} usedUnits={}/{} state={} conflicts={}",
                report.restoredReservations(), report.activeCount(),
                report.heavyActiveCount(), report.usedUnits(),
                report.configuredMaxUnits(), report.admissionState(), report.conflicts());
        return true;
    }

    private void appendUnresolvedWaitMemberReservations(List<DataAnalysisReservation> reservations,
                                                        List<String> quarantined) {
        long afterId = 0;
        final int pageSize = 200;
        var identity = ownershipGateway.requireIdentity();
        while (true) {
            List<WaitMember> page;
            try {
                page = waitGroupStore.scanUnresolvedPythonMembersForCapacity(
                        identity.deploymentId(), identity.laneTag(), afterId, pageSize);
            } catch (RuntimeException scanFailure) {
                log.error("Cannot scan unresolved Python wait members; capacity admission remains closed", scanFailure);
                quarantined.add("wait-member-scan-after:" + afterId);
                return;
            }
            if (page == null) {
                quarantined.add("wait-member-scan-null-after:" + afterId);
                return;
            }
            if (page.size() > pageSize) {
                quarantined.add("wait-member-scan-oversized-after:" + afterId);
                return;
            }
            for (WaitMember member : page) {
                if (member == null || member.getId() == null || member.getId() <= afterId) {
                    quarantined.add("wait-member-page-order-after:" + afterId);
                    return;
                }
                afterId = member.getId();
                try {
                    // The wait-member table is shared by main Beta and every lane. Only this
                    // deployment generation may rebuild its own in-process capacity ledger.
                    if (ownershipGateway.findOwnedRun(member.getRunId()) == null) {
                        continue;
                    }
                    appendWaitMemberReservation(member, reservations);
                } catch (RuntimeException invalid) {
                    log.error("Unresolved Python member has no reliable capacity proof: member={} run={} reason={}",
                            member.getId(), member.getRunId(), invalid.getMessage());
                    quarantined.add("wait-member:" + member.getId());
                }
            }
            if (page.size() < pageSize) {
                return;
            }
        }
    }

    private void appendWaitMemberReservation(WaitMember member,
                                             List<DataAnalysisReservation> reservations) {
        if (AgentToolRegistry.jobKind(member.getToolName()) != AsyncToolTaskKind.SANDBOX_TOOL) {
            throw new IllegalStateException("scan returned a member that is not a durable sandbox tool");
        }
        WaitMemberState state = member.stateEnum();
        if (state != WaitMemberState.PENDING && state != WaitMemberState.RUNNING
                && state != WaitMemberState.CANCELED && state != WaitMemberState.LATE) {
            throw new IllegalStateException("scan returned a settled member");
        }
        String proofJson = member.getDispatchProofJson();
        if (proofJson == null || proofJson.isBlank()) {
            if (state == WaitMemberState.PENDING) {
                // No pre-create proof was persisted, hence there is no durable reservation to rebuild.
                return;
            }
            throw new IllegalStateException("unresolved member is missing dispatch proof");
        }
        WaitMemberDispatchProof proof = WaitMemberDispatchProof.fromJson(proofMapper, proofJson)
                .orElseThrow(() -> new IllegalStateException("dispatch proof is unreadable"));
        DataAnalysisReservation reservation;
        try {
            reservation = proofMapper.readValue(proof.reservationJson(), DataAnalysisReservation.class);
        } catch (Exception invalid) {
            throw new IllegalStateException("reservation proof is unreadable", invalid);
        }
        if (member.getRunId() == null || member.getGroupId() == null
                || member.getToolCallId() == null || member.getExternalOperationId() == null) {
            throw new IllegalStateException("member identity is incomplete");
        }
        WaitGroup group = waitGroupStore.findGroup(member.getGroupId()).orElse(null);
        if (group == null || !member.getRunId().equals(group.getRunId())) {
            throw new IllegalStateException("member has no matching persisted segment");
        }
        String durableCallId = DurableToolCallIds.forTool(
                member.getToolName(), member.getToolCallId(), group.identity().segment());
        if (!member.getRunId().equals(reservation.identity().runId())
                || !durableCallId.equals(reservation.identity().toolCallId())
                || !member.getExternalOperationId().equals(proof.operationId())
                || !proof.operationId().equals(reservation.operationId())) {
            throw new IllegalStateException("member, proof and reservation identities differ");
        }
        if (reservation.state() == DataAnalysisReservationState.RELEASED
                || proof.taskId() == null && reservation.state() != DataAnalysisReservationState.PREPARING
                || proof.taskId() != null && !proof.taskId().equals(reservation.taskId())) {
            throw new IllegalStateException("reservation state or task identity differs from dispatch proof");
        }
        reservations.add(reservation);
    }
}
