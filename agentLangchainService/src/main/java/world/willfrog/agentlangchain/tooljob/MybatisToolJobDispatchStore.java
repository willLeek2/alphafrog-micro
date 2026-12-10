package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WaitGroupMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.platform.workitem.UnknownSchedulerVersionException;
import world.willfrog.agentlangchain.control.dualpool.DualPoolToolJobExecutionContext;

/**
 * 任务表上的长工具派发事实实现。
 *
 * <p>旧实现把派发事实写在运行表的锚点列上；本次改造删掉该列之后，
 * 事实只存在任务行：请求快照在 {@code request_json}、任务编号在 {@code task_id}、
 * 资源档位凭证在 {@code reservation_json}。本类做调用前的能力与上下文检查。</p>
 */
@Service
@Slf4j
public class MybatisToolJobDispatchStore implements ToolJobDispatchStore {

    private final AgentRunMapper agentRunMapper;
    private final WaitGroupMapper waitGroupMapper;
    private final ToolJobConfig config;
    private final ObjectMapper objectMapper;

    public MybatisToolJobDispatchStore(
            AgentRunMapper agentRunMapper,
            WaitGroupMapper waitGroupMapper,
            ToolJobConfig config,
            ObjectMapper objectMapper) {
        this.agentRunMapper = agentRunMapper;
        this.waitGroupMapper = waitGroupMapper;
        this.config = config;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean isInvocationBlocked(String runId) {
        try {
            AgentRun run = agentRunMapper.findById(runId);
            if (run == null) {
                return true;
            }
            if (SchedulerVersion.isRetiredRaw(run.getSchedulerVersion())) {
                // 已下线版本的行不会进入执行链。这里不替它们开门或关门，保持跳过：
                // 真正的执行入口只受理当前可执行版本。
                return false;
            }
            SchedulerVersion schedulerVersion = SchedulerVersion.fromWire(run.getSchedulerVersion());
            if (!schedulerVersion.isDualPool()) {
                return false;
            }
            if (!config.isDurableRecoveryEnabled()) {
                // 长工具开关关闭时对双池长工具失败关闭：不让外部任务先创建、后等着有人接手。
                // 由部署侧打开开关放开；打开后仍要求发起线程带着完整的工作项身份。
                return true;
            }
            // 双池长工具只在节点执行上下文完整时开放。缺少任一工作项身份时继续失败关闭，
            // 避免外部任务已经创建，却没有可恢复的 WAITING/RESUMABLE 所有者。
            DualPoolToolJobExecutionContext.Snapshot snapshot =
                    DualPoolToolJobExecutionContext.current();
            return snapshot == null
                    || snapshot.identity() == null
                    || !runId.equals(snapshot.identity().runId())
                    || snapshot.versions() == null
                    || snapshot.claimant() == null
                    || snapshot.claimant().isBlank();
        } catch (UnknownSchedulerVersionException e) {
            log.error("Python sandbox invocation rejected because scheduler version is unavailable: runId={}",
                    runId, e);
            return true;
        }
    }
}
