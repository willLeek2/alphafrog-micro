package world.willfrog.agentlangchain.gateway;

import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;

import java.time.OffsetDateTime;
import java.util.Objects;

/**
 * 受理入口的所有权判定：当前进程只允许处理本部署、本泳道（deployment + lane）的 Run。
 *
 * <p>这是流量分发与业务逻辑的分工范围。分发相关的两类判定都收在本包：
 * 入站恢复泳道见 {@link LaneScopeGateway}；「当前进程允许处理哪些行」在这里。
 * 用户入口（取消/暂停/恢复/追问的归属校验）都必须先经过本类；业务包只接收已经判定过归属的 Run，
 * 后续写入条件只用业务字段（run id、user、status、租约 token、operationId），不再按「有没有部署身份」分叉 SQL。</p>
 *
 * <p>归属判定 fail-closed：{@link DeploymentIdentityProvider#current()} 在部署身份缺失时
 * 直接抛异常，不存在「身份为空就跳过栅栏」的静默回落。Run 行上的部署身份由受理入口写入且
 * 不可变，因此一次归属读取的结论在整条处理链内保持有效。</p>
 */
@Service
public class RunOwnershipGateway {

    private final DeploymentIdentityProvider identityProvider;
    private final AgentRunMapper runMapper;

    public RunOwnershipGateway(DeploymentIdentityProvider identityProvider,
                               AgentRunMapper runMapper) {
        this.identityProvider = identityProvider;
        this.runMapper = runMapper;
    }

    /** 受理入口一次性读取可信部署身份；缺失即失败。 */
    public DeploymentIdentity requireIdentity() {
        return identityProvider.current();
    }

    /**
     * 当前进程的部署标识。业务代码只需要这个字符串，不把身份值本身带出 gateway 包。
     *
     * <p>与 {@link #requireIdentity()} 读的是同一份身份；缺失时同样直接抛异常。</p>
     */
    public String currentDeploymentId() {
        return identityProvider.current().deploymentId();
    }

    /** 当前进程的泳道标识；主泳道为空。业务代码只拿这个字符串。 */
    public String currentLaneTag() {
        return identityProvider.current().laneTag();
    }

    /** 该行是否属于本部署、本泳道。行不存在时返回 false；部署身份缺失抛异常。 */
    public boolean owns(String runId) {
        AgentRun run = runMapper.findById(runId);
        return owns(run);
    }

    /** 该行是否属于本部署、本泳道（内存判定，用于刚扫描出的 Run）。 */
    public boolean owns(AgentRun run) {
        if (run == null) {
            return false;
        }
        DeploymentIdentity local = identityProvider.current();
        return Objects.equals(local.deploymentId(), run.getDeploymentId())
                && Objects.equals(local.laneTag(), run.getLaneTag());
    }

    /** 本部署、本泳道的行；不属于本部署或本泳道、或不存在时返回 null。 */
    public AgentRun findOwnedRun(String runId) {
        DeploymentIdentity local = identityProvider.current();
        return runMapper.findByIdForDeployment(
                runId, local.deploymentId(), local.laneTag());
    }

    /** 本部署、本泳道且属于该用户的行；否则返回 null。 */
    public AgentRun findOwnedRunForUser(String runId, String userId) {
        DeploymentIdentity local = identityProvider.current();
        return runMapper.findByIdAndUserForDeployment(
                runId, userId, local.deploymentId(), local.laneTag());
    }

    /**
     * 用户控制入口（取消/暂停/恢复）的归属校验：不属于本部署、本泳道时保持既有用户可见错误。
     */
    public AgentRun requireOwnedRunForUser(String runId, String userId) {
        AgentRun run = findOwnedRunForUser(runId, userId);
        if (run == null) {
            throw new IllegalStateException("原测试部署已停用");
        }
        return run;
    }

    /**
     * 受理入口：追问准入。只有 Run 仍完成且归属本部署、本泳道时，才在写消息前转回待执行状态。
     */
    public int admitFollowUp(String runId, String userId, OffsetDateTime ttlExpiresAt) {
        DeploymentIdentity local = identityProvider.current();
        return runMapper.admitFollowUpForDeployment(
                runId, userId, local.deploymentId(), local.laneTag(), ttlExpiresAt);
    }

}
