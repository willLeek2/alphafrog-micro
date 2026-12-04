package world.willfrog.agent.platform.workitem;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.mapper.NodeWorkItemMapper;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;

/**
 * 进程崩溃丢失 finally 回执时补归还节点额度，限本部署、本泳道。
 *
 * <p>「旧执行者已退出」的凭据是租约列：按数据库服务端时钟已到期，或为空值（这一段已不再由
 * 任何执行者持有）。不再读容器编号、主机名或宿主进程视图。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ExitedNodeWorkerReconciler {
    private final NodeWorkItemMapper mapper;
    private final MybatisNodeWorkItemStore store;
    private final DeploymentIdentityProvider identityProvider;
    private long scanCursor;

    @Scheduled(initialDelayString = "${agent.langchain.dual-pool.node-exit-reconcile-initial-ms:10000}",
            fixedDelayString = "${agent.langchain.dual-pool.node-exit-reconcile-interval-ms:30000}")
    public void reconcile() {
        DeploymentIdentity identity = identityProvider.current();
        var candidates = mapper.scanUnreleasedExitedCandidates(
                identity.deploymentId(), identity.laneTag(), scanCursor, 100);
        if (candidates.isEmpty()) {
            scanCursor = 0;
            return;
        }
        for (NodeWorkItem item : candidates) {
            scanCursor = item.getId();
            try {
                if (store.reconcileExitedWorker(item.identity(), item.getClaimEpoch())) {
                    log.info("已凭租约到期或为空补归还节点额度：{} 代际 {}",
                            item.identity().describe(), item.getClaimEpoch());
                }
            } catch (RuntimeException e) {
                log.error("节点退出额度对账失败：{}", item.identity().describe(), e);
            }
        }
    }
}
