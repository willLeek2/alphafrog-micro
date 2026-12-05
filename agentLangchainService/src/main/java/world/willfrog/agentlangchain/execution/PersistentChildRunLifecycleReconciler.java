package world.willfrog.agentlangchain.execution;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunIntentView;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.facade.LangchainRunControlService;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.agent.idl.CancelAgentRunRequest;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.util.List;
import java.util.Objects;

/** Repairs child terminal facts and propagates parent cancellation after crashes. */
@Component
@Slf4j
public class PersistentChildRunLifecycleReconciler {
    private static final int PAGE_SIZE = 100;

    private final ChildRunIntentStore intents;
    private final RunOwnershipGateway ownership;
    private final LangchainRunControlService controls;
    private final DualPoolRunAdmissionRegistry admissions;
    private final PersistentChildRunCoordinator coordinator;
    private final TransactionTemplate transactions;

    public PersistentChildRunLifecycleReconciler(ChildRunIntentStore intents,
                                                 RunOwnershipGateway ownership,
                                                 LangchainRunControlService controls,
                                                 DualPoolRunAdmissionRegistry admissions,
                                                 PersistentChildRunCoordinator coordinator,
                                                 PlatformTransactionManager transactionManager) {
        this.intents = intents;
        this.ownership = ownership;
        this.controls = controls;
        this.admissions = admissions;
        this.coordinator = coordinator;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * 第五步唯一的子运行巡检：先补投已受理但还没启动的子运行，再处理父运行终止与容量收尾。
     *
     * <p>设计把「待启动」与「父运行终止」合成一个持久扫描。这里复用协调器的补投实现，
     * 由本任务每秒调用一次，避免再保留第二个补扫定时器；旧的投递与创建成员修复定时器
     * 只为第五步上线前已经挂起的行保留一个发布周期。</p>
     */
    @Scheduled(fixedDelayString = "${agent.langchain.child-run.lifecycle-poll-ms:1000}")
    public void reconcile() {
        try {
            coordinator.restoreAcceptedChildren();
        } catch (RuntimeException failure) {
            log.error("子 Run 待启动补投失败，保留持久记录重试", failure);
        }
        String afterRoot = null;
        for (int rootPage = 0; rootPage < 10; rootPage++) {
            List<String> roots;
            try {
                DeploymentIdentity identity = ownership.requireIdentity();
                roots = intents.listReservedRootRunIdsForDeployment(afterRoot, PAGE_SIZE,
                        identity.deploymentId(), identity.laneTag());
            } catch (RuntimeException failure) {
                log.error("子 Run 根树收尾扫描失败，保留持久容量待重试", failure);
                return;
            }
            if (roots.isEmpty()) {
                return;
            }
            for (String root : roots) {
                reconcileRoot(root);
                afterRoot = root;
            }
            if (roots.size() < PAGE_SIZE) {
                return;
            }
        }
    }

    private void reconcileRoot(String root) {
        if (ownership.findOwnedRun(root) == null) {
            return;
        }
        long afterIntent = 0L;
        for (int page = 0; page < 10; page++) {
            List<ChildRunIntentView> children;
            try {
                children = intents.listUnsettledByRoot(root, afterIntent, PAGE_SIZE);
            } catch (RuntimeException failure) {
                log.error("根树中的子 Run 收尾扫描失败: rootRunId={}", root, failure);
                return;
            }
            if (children.isEmpty()) {
                break;
            }
            for (ChildRunIntentView child : children) {
                afterIntent = child.intentId();
                try {
                    reconcileChild(child);
                } catch (RuntimeException failure) {
                    log.error("子 Run 收尾仍待重试: intentId={} childRunId={}",
                            child.intentId(), child.childRunId(), failure);
                }
            }
            if (children.size() < PAGE_SIZE) {
                break;
            }
        }
        admissions.reconcileRootPermit(root);
    }

    private void reconcileChild(ChildRunIntentView intent) {
        AgentRun parent = ownership.findOwnedRun(intent.parentRunId());
        if (parent == null) {
            throw new IllegalStateException("parent Run missing or belongs to another deployment");
        }
        boolean parentStopped = terminal(parent.getStatus())
                || parent.getStatus() == AgentRunStatus.CANCELING
                || !Objects.equals(parent.getRunControlVersion(), intent.parentControlVersion())
                || !Objects.equals(parent.getPlanGeneration(), intent.planGeneration());
        if (intent.acceptedAt() == null) {
            if (parentStopped) {
                boolean canceled = Boolean.TRUE.equals(transactions.execute(
                        ignored -> intents.cancelUnacceptedIfParentChanged(intent.intentId())));
                if (canceled) {
                    log.info("Parent stopped; unaccepted child intent canceled: rootRunId={} "
                                    + "parentRunId={} childRunId={} intentId={} parentVersion={} "
                                    + "reservedVersion={}",
                            intent.rootRunId(), intent.parentRunId(), intent.childRunId(),
                            intent.intentId(), parent.getRunControlVersion(),
                            intent.parentControlVersion());
                }
            }
            return;
        }
        AgentRun child = ownership.findOwnedRun(intent.childRunId());
        if (child == null) {
            throw new IllegalStateException("accepted child Run missing or belongs to another deployment");
        }
        if (terminal(child.getStatus())) {
            transactions.execute(ignored -> {
                intents.markChildTerminal(child.getId());
                intents.markPhysicalStopped(child.getId());
                return null;
            });
            return;
        }
        if (parentStopped) {
            boolean requested = Boolean.TRUE.equals(transactions.execute(
                    ignored -> intents.requestCancellation(child.getId())));
            if (requested) {
                log.info("Parent stopped; accepted child cancellation requested: rootRunId={} "
                                + "parentRunId={} childRunId={} intentId={} parentVersion={} "
                                + "reservedVersion={}",
                        intent.rootRunId(), intent.parentRunId(), child.getId(), intent.intentId(),
                        parent.getRunControlVersion(), intent.parentControlVersion());
            }
            controls.cancelRun(CancelAgentRunRequest.newBuilder()
                    .setId(child.getId()).setUserId(child.getUserId()).build());
        }
    }

    private static boolean terminal(AgentRunStatus status) {
        return status == AgentRunStatus.COMPLETED || status == AgentRunStatus.PARTIAL
                || status == AgentRunStatus.FAILED || status == AgentRunStatus.CANCELED
                || status == AgentRunStatus.EXPIRED;
    }
}
