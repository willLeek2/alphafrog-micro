package world.willfrog.agentlangchain.acceptance;

import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agentlangchain.extension.ReleasePolicyExtension;
import world.willfrog.agentlangchain.extension.ReleasePolicyUnavailableException;
import world.willfrog.agentlangchain.extension.RunReleasePolicy;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验收构建里的放行策略扩展：按 Run 取预置数据里的策略，同一个 Run 每次取到同一个会话。
 *
 * <p>会话必须按 Run 固定：压住计时这类进程内状态挂在会话上，每次新造一个会让超时放行时限永远从零
 * 重新计时。策略本身由 {@link AcceptanceRunPolicyRegistry} 缓存并核对内容摘要，这里只负责把
 * 它包成中立接口要的会话。</p>
 *
 * <p>验收专用的异常在交界处翻译成 {@link ReleasePolicyUnavailableException}：生产源码不认识
 * 验收异常，结果接收方按这个中立异常把成员按失败收尾。</p>
 */
@Component
public class AcceptanceReleasePolicyExtension implements ReleasePolicyExtension {

    private final AcceptanceRunPolicyRegistry policies;
    private final WaitGroupStore waitGroupStore;
    private final AcceptanceReleasePointStore releasePoints;
    private final FixtureRuleHitStore ruleHitStore;
    private final Map<String, AcceptanceRunReleasePolicy> sessions = new ConcurrentHashMap<>();

    public AcceptanceReleasePolicyExtension(AcceptanceRunPolicyRegistry policies,
                                            WaitGroupStore waitGroupStore,
                                            AcceptanceReleasePointStore releasePoints,
                                            FixtureRuleHitStore ruleHitStore) {
        this.policies = policies;
        this.waitGroupStore = waitGroupStore;
        this.releasePoints = releasePoints;
        this.ruleHitStore = ruleHitStore;
    }

    @Override
    public Optional<RunReleasePolicy> forRun(AgentRun run) {
        if (run == null || run.getId() == null) {
            return Optional.empty();
        }
        try {
            Optional<AcceptanceReleasePolicy> policy = policies.policyForRun(run);
            if (policy.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(sessions.computeIfAbsent(run.getId(), runId ->
                    new AcceptanceRunReleasePolicy(runId, policy.get(), waitGroupStore,
                            releasePoints, ruleHitStore)));
        } catch (AcceptanceFixtureExecutionException e) {
            throw new ReleasePolicyUnavailableException(e.getMessage(), e);
        }
    }

    @Override
    public void onRunFinalized(String runId) {
        if (runId == null) {
            return;
        }
        AcceptanceRunReleasePolicy session = sessions.remove(runId);
        if (session != null) {
            session.evict();
        }
    }

    @Override
    public void forgetMember(String runId, long groupId, String memberIdentity) {
        AcceptanceRunReleasePolicy session = runId == null ? null : sessions.get(runId);
        if (session != null) {
            session.forgetMember(groupId, memberIdentity);
        }
    }

    @Override
    public int heldMemberCount() {
        int total = 0;
        for (AcceptanceRunReleasePolicy session : sessions.values()) {
            total += session.heldCount();
        }
        return total;
    }
}
