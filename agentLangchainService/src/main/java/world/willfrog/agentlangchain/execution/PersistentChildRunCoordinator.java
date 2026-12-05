package world.willfrog.agentlangchain.execution;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunIntentView;
import world.willfrog.agent.platform.childrun.ChildRunOutboxDelivery;
import world.willfrog.agent.platform.childrun.ChildRunAcceptanceControls;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.control.dualpool.RunCoordinationHint;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.List;

/** Replays durable child creation requests and re-admits accepted child Runs after process exit. */
@Component
@Slf4j
public class PersistentChildRunCoordinator {
    private final ChildRunIntentStore intentStore;
    private final AgentRunEventService runEventService;
    private final RunOwnershipGateway ownership;
    private final WaitGroupStore waitGroups;
    private final DualPoolRunAdmissionRegistry admissionRegistry;
    private final DualPoolRunPipeline runPipeline;
    private final TransactionTemplate transactions;
    private final String owner = "child-run-outbox-" + UUID.randomUUID();
    private final int batchSize;
    private long launchScanCursor;

    public PersistentChildRunCoordinator(ChildRunIntentStore intentStore,
                                         AgentRunEventService runEventService,
                                         RunOwnershipGateway ownership,
                                         WaitGroupStore waitGroups,
                                         DualPoolRunAdmissionRegistry admissionRegistry,
                                         DualPoolRunPipeline runPipeline,
                                         PlatformTransactionManager transactionManager,
                                         @Value("${agent.langchain.child-run.outbox-batch-size:32}") int batchSize) {
        this.intentStore = intentStore;
        this.runEventService = runEventService;
        this.ownership = ownership;
        this.waitGroups = waitGroups;
        this.admissionRegistry = admissionRegistry;
        this.runPipeline = runPipeline;
        this.transactions = new TransactionTemplate(transactionManager);
        this.batchSize = Math.max(1, Math.min(batchSize, 256));
    }

    /**
     * 第五步上线前已经写入投递队列的子运行创建请求，仍按租期投递完成。
     *
     * <p>新路径不再写这张队列；等旧行排空并经过一个发布周期后，本方法与投递队列一起删除。
     * 保留它是为了让升级瞬间仍在途的第四步运行按原路径收尾，而不是永久挂起。</p>
     */
    @Scheduled(fixedDelayString = "${agent.langchain.child-run.outbox-poll-ms:1000}")
    public void deliverDueChildren() {
        for (int index = 0; index < batchSize; index++) {
            Optional<ChildRunOutboxDelivery> claimed;
            try {
                OffsetDateTime now = OffsetDateTime.now();
                String token = UUID.randomUUID().toString();
                DeploymentIdentity identity = ownership.requireIdentity();
                claimed = transactions.execute(ignored -> intentStore.claimDueOutboxForDeployment(
                        owner, token, now, now.plusSeconds(30),
                        identity.deploymentId(), identity.laneTag()));
            } catch (RuntimeException failure) {
                log.error("子 Run 创建请求领取失败，保留数据库投递记录等待重试", failure);
                return;
            }
            if (claimed == null || claimed.isEmpty()) {
                return;
            }
            ChildRunOutboxDelivery delivery = claimed.get();
            try {
                AgentRun child = transactions.execute(ignored -> acceptAndCreate(delivery));
                if (child != null) {
                    launch(child);
                }
            } catch (RuntimeException failure) {
                // CLAIMED lease expires. The next delivery uses the same intent and child id.
                log.error("子 Run 创建未完成，将按持久投递租期重试: intentId={} childRunId={}",
                        delivery.intentId(), delivery.childRunId(), failure);
            }
        }
    }

    private AgentRun acceptAndCreate(ChildRunOutboxDelivery delivery) {
        AgentRun parent = ownership.findOwnedRun(delivery.parentRunId());
        if (parent == null) {
            throw new IllegalStateException("子 Run 创建时父 Run 不属于当前部署、当前泳道");
        }
        if (!intentStore.markAccepted(delivery.outboxId(), delivery.claimToken())) {
            intentStore.cancelUnacceptedIfParentChanged(delivery.intentId());
            return null;
        }
        if (!delivery.parentSchedulerVersion().equals(parent.getSchedulerVersion())
                || !delivery.parentDeploymentId().equals(parent.getDeploymentId())
                || !java.util.Objects.equals(delivery.parentLaneTag(), parent.getLaneTag())) {
            throw new IllegalStateException("子 Run 创建时父级冻结身份不一致");
        }
        WaitGroup group = waitGroups.findGroup(delivery.parentWaitGroupId())
                .orElseThrow(() -> new IllegalStateException("子 Run 创建时父等待组不存在"));
        WaitMember member = waitGroups.findMemberByIdentity(delivery.parentWaitGroupId(),
                        delivery.parentMemberIdentity())
                .orElseThrow(() -> new IllegalStateException("子 Run 创建时父工具成员不存在"));
        ChildRunAcceptanceControls.MemberIdentity bindingIdentity =
                ChildRunAcceptanceControls.requireMemberIdentity(delivery, group, member);
        return runEventService.createChildRun(parent, delivery.childRunId(), delivery.rootRunId(),
                delivery.goal(), delivery.context(), delivery.childModelName(),
                delivery.childEndpointName(), delivery.childMaxSteps(), bindingIdentity);
    }

    private void launch(AgentRun child) {
        if (ownership.findOwnedRun(child.getId()) == null) {
            log.warn("子 Run 不属于当前部署、当前泳道，停止投递: runId={}", child.getId());
            return;
        }
        if (!admissionRegistry.isAdmitted(child.getId())) {
            if (!admissionRegistry.acquireAcceptedChildOwnership(child.getId())) {
                log.warn("子 Run 已持久受理，当前进程尚未取得服务所有权，等待扫描补投: runId={}", child.getId());
                return;
            }
            if (!admissionRegistry.admitNewRun(child.getId(), SchedulerVersion.DUAL_POOL_V2.name())) {
                log.warn("子 Run 已持久受理，当前进程尚未取得执行资格，等待扫描补投: runId={}", child.getId());
                return;
            }
        }
        try {
            runPipeline.enqueue(child, RunCoordinationHint.Reason.NEW_RUN);
        } catch (RuntimeException failure) {
            // The durable child record remains discoverable even if an in-memory hint fails.
            log.warn("子 Run 已受理但执行提示未发出，等待扫描补投: runId={} reason={}",
                    child.getId(), failure.getMessage());
        }
    }

    /**
     * 补投已受理但还没启动的子运行。
     *
     * <p>第五步由 {@link PersistentChildRunLifecycleReconciler} 的每秒巡检调用，不再单独注册定时任务；
     * 这样「待启动」与「父运行终止」只占一个持久扫描。</p>
     */
    public synchronized void restoreAcceptedChildren() {
        List<ChildRunIntentView> page;
        try {
            DeploymentIdentity identity = ownership.requireIdentity();
            page = intentStore.listAcceptedChildrenNeedingLaunchForDeployment(
                    launchScanCursor, batchSize, identity.deploymentId(), identity.laneTag());
        } catch (RuntimeException failure) {
            log.error("已受理子 Run 补扫失败，保留持久记录重试", failure);
            return;
        }
        if (page.isEmpty()) {
            launchScanCursor = 0L;
            return;
        }
        for (ChildRunIntentView intent : page) {
            launchScanCursor = intent.intentId();
            if (intent.childRunStatus() == null) {
                log.error("子 Run 意图已受理但主记录缺失，停止补投: intentId={} childRunId={}",
                        intent.intentId(), intent.childRunId());
                continue;
            }
            AgentRun parent = ownership.findOwnedRun(intent.parentRunId());
            AgentRun child = ownership.findOwnedRun(intent.childRunId());
            if (parent == null || child == null) {
                log.warn("父或子 Run 不属于当前部署、当前泳道，停止补投: intentId={}", intent.intentId());
                continue;
            }
            if (parentStopped(parent, intent)) {
                // 父运行已终止、取消中或版本已前进：这一条不再准入，
                // 留给同一轮后面的父运行终止处理发起取消与名额归还。
                continue;
            }
            if (!admissionRegistry.isAdmitted(child.getId())
                    || child.getStatus() == world.willfrog.agent.platform.model.AgentRunStatus.RECEIVED) {
                try {
                    launch(child);
                } catch (RuntimeException failure) {
                    log.warn("子 Run 仍待补投: intentId={} reason={}", intent.intentId(), failure.getMessage());
                }
            }
        }
        if (page.size() < batchSize) {
            launchScanCursor = 0L;
        }
    }

    /**
     * 父运行是否已经不该再启动新的子运行：终止或取消中，或者控制版本、计划代际已经前进。
     *
     * <p>判定口径与 {@link PersistentChildRunLifecycleReconciler} 的父运行终止处理一致，
     * 这样补投不会抢在取消之前把子运行启动起来。</p>
     */
    private static boolean parentStopped(AgentRun parent,
                                         world.willfrog.agent.platform.childrun.ChildRunIntentView intent) {
        if (parent.getStatus() == null) {
            return true;
        }
        return switch (parent.getStatus()) {
            case CANCELING, CANCELED, COMPLETED, PARTIAL, FAILED, EXPIRED -> true;
            default -> !java.util.Objects.equals(parent.getRunControlVersion(), intent.parentControlVersion())
                    || !java.util.Objects.equals(parent.getPlanGeneration(), intent.planGeneration());
        };
    }
}
