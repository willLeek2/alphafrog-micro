package world.willfrog.agentlangchain.execution;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunIntentView;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.control.dualpool.RunCoordinationHint;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.util.List;

/** Replays durable child creation requests and re-admits accepted child Runs after process exit. */
@Component
@Slf4j
public class PersistentChildRunCoordinator {
    private final ChildRunIntentStore intentStore;
    private final AgentRunEventService runEventService;
    private final RunOwnershipGateway ownership;
    private final DualPoolRunAdmissionRegistry admissionRegistry;
    private final DualPoolRunPipeline runPipeline;
    private final int batchSize;
    private long launchScanCursor;

    public PersistentChildRunCoordinator(ChildRunIntentStore intentStore,
                                         AgentRunEventService runEventService,
                                         RunOwnershipGateway ownership,
                                         DualPoolRunAdmissionRegistry admissionRegistry,
                                         DualPoolRunPipeline runPipeline,
                                         @Value("${agent.langchain.child-run.outbox-batch-size:32}") int batchSize) {
        this.intentStore = intentStore;
        this.runEventService = runEventService;
        this.ownership = ownership;
        this.admissionRegistry = admissionRegistry;
        this.runPipeline = runPipeline;
        this.batchSize = Math.max(1, Math.min(batchSize, 256));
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
