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
 * 资源档位凭证在 {@code reservation_json}。本类只做三件事：调用前的能力与上下文检查、
 * executeQuery 会话准入加成员证明的同一事务提交、原样重放前的续占。</p>
 */
@Service
@Slf4j
public class MybatisToolJobDispatchStore implements ToolJobDispatchStore {

    private final AgentRunMapper agentRunMapper;
    private final WaitGroupMapper waitGroupMapper;
    private final ToolJobConfig config;
    private final ObjectMapper objectMapper;
    private final int sessionStaleSeconds;

    public MybatisToolJobDispatchStore(
            AgentRunMapper agentRunMapper,
            WaitGroupMapper waitGroupMapper,
            ToolJobConfig config,
            ObjectMapper objectMapper,
            @Value("${alphafrog.data-analysis.session-stale-seconds:600}") int sessionStaleSeconds) {
        this.agentRunMapper = agentRunMapper;
        this.waitGroupMapper = waitGroupMapper;
        this.config = config;
        this.objectMapper = objectMapper;
        this.sessionStaleSeconds = sessionStaleSeconds > 0 ? sessionStaleSeconds : 600;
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

    @Override
    @Transactional
    public boolean prepareExecuteQueryMember(String runId, long groupId, String memberIdentity,
                                             String toolName, WaitMemberDispatchProof proof) {
        if (proof == null || proof.taskConfirmed() || proof.workspaceRefused()) {
            return false;
        }
        // 会话锁的键是 user_id，必须先从运行表取；运行已终态时直接放弃。
        AgentRun run = agentRunMapper.findById(runId);
        if (run == null || run.getStatus() != AgentRunStatus.EXECUTING) {
            return false;
        }
        String userId = run.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new SessionQueryAdmissionException(
                    "SESSION_USER_ID_MISSING",
                    "alphafrog_agent_run.user_id is missing; cannot serialize executeQuery by session",
                    false);
        }
        agentRunMapper.lockExecuteQuerySession(userId);
        ensureSessionFree(userId, toolName, proof.operationId());
        // 成员行与工作项行进入同一把行锁，随后才允许写成员证明。
        if (waitGroupMapper.lockPreparingSqlMemberContext(runId, groupId, memberIdentity) == null) {
            return false;
        }
        String proofJson = proof.toJson(objectMapper);
        if (waitGroupMapper.countPreparingSqlMemberOwner(runId, groupId, memberIdentity,
                proof.operationId(), proofJson) != 1) {
            return false;
        }
        return waitGroupMapper.recordMemberPreparing(groupId, memberIdentity,
                proof.operationId(), proofJson) == 1;
    }

    @Override
    @Transactional
    public boolean renewExecuteQueryReplayClaim(String runId, long groupId, String memberIdentity,
                                                String toolName, String operationId, String requestFingerprint,
                                                String createRequestJson, long planGeneration,
                                                long runControlVersion) {
        AgentRun run = agentRunMapper.findById(runId);
        if (run == null) {
            return false;
        }
        String userId = run.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new SessionQueryAdmissionException(
                    "SESSION_USER_ID_MISSING",
                    "alphafrog_agent_run.user_id is missing; cannot serialize executeQuery by session",
                    false);
        }
        agentRunMapper.lockExecuteQuerySession(userId);
        ensureSessionFree(userId, toolName, operationId);
        return waitGroupMapper.renewExecuteQueryReplayClaim(runId, groupId, memberIdentity, toolName,
                operationId, requestFingerprint, createRequestJson,
                planGeneration, runControlVersion) == 1;
    }

    /**
     * 同一用户同一时刻只允许一条 executeQuery 在途。
     *
     * <p>在途判断直接数任务行：其它非终态运行上待派发或执行中的查询，以及本运行里
     * 别的查询成员都会命中；当前操作自己的行排除在外，否则原样重放永远看不到空闲。
     * 还没有请求快照、也没有任务编号的草稿行不算占用；它们和当前这次派发属于同一批，
     * 混进来会让同批成员互相误判。陈旧行按任务行的更新时刻排除，避免崩溃残留永久挡住会话。</p>
     */
    private void ensureSessionFree(String userId, String toolName, String currentOperationId) {
        int inFlight = waitGroupMapper.countInFlightExecuteQueryByUser(
                userId, toolName, currentOperationId, sessionStaleSeconds);
        if (inFlight > 0) {
            throw new SessionQueryAdmissionException(
                    "SESSION_QUERY_IN_PROGRESS",
                    "another executeQuery is already running in this session; wait for it to finish or retry shortly",
                    true);
        }
    }
}
