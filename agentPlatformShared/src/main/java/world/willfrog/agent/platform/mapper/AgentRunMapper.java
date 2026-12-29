package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.time.OffsetDateTime;
import java.util.List;

@Mapper
public interface AgentRunMapper {

    int insert(AgentRun run);

    AgentRun findById(@Param("id") String id);

    AgentRun findByIdForDeployment(
            @Param("id") String id,
            @Param("deploymentId") String deploymentId,
            @Param("laneTag") String laneTag);

    AgentRun findByIdAndUser(@Param("id") String id, @Param("userId") String userId);

    /** 删除调用树时锁住根 Run，防止状态在检查与删除之间变化。 */
    AgentRun findByIdAndUserForUpdate(@Param("id") String id, @Param("userId") String userId);

    /** 子 Run 是内部执行记录，不接受用户直接暂停、恢复或删除。 */
    boolean isChildRun(@Param("id") String id);

    /** 锁住本根树已建立的子 Run；未受理的意图没有对应主记录。 */
    List<AgentRun> listChildRunsByRootForUpdate(@Param("rootRunId") String rootRunId);

    /** 删除前持久封住 Run；已封住时仍返回一行，便于原请求重试。 */
    int markDeletionStarted(@Param("id") String id, @Param("userId") String userId);

    /** 恢复和新的持久资源派发共用这一条数据库真相。 */
    boolean isDeletionStarted(@Param("id") String id);

    /** 清理中或已过期的 Run 不得再取得持久资源。 */
    String findWorkspaceLifecycleState(@Param("id") String id);

    /** 终态且所有异步责任已结清的 Run 才能进入自动清理；数据库条件负责并发复核。 */
    int markWorkspaceCleanupStarted(@Param("id") String id);

    /** 归档上传前确认等待组已空、沙箱异步任务未运行或停机已确认。 */
    boolean isWorkspaceRetentionSettled(@Param("id") String id);

    /** 沙箱报告活跃时间变化后，只撤销尚未完成的自动清理标记。 */
    int clearWorkspaceCleanupStarted(@Param("id") String id);

    /** 沙箱确认删盘后永久阻止同一 Run 再创建工作区，并清掉已结清锚点的完整请求正文。 */
    int markWorkspaceExpired(@Param("id") String id);

    /** 补偿上一轮中途停止的自动清理，不按 Agent 部署代际过滤。 */
    List<String> scanWorkspaceCleanupStarted(@Param("deploymentId") String deploymentId,
                                             @Param("afterRunId") String afterRunId,
                                             @Param("limit") int limit);

    /** 当前部署所有代际中出现过的工作区泳道；返回 Run 载体保留空泳道行。 */
    List<AgentRun> listWorkspaceRetentionLanes(@Param("deploymentId") String deploymentId);

    /** 最终物理删除只允许已封住的 Run。 */
    int deleteMarkedByIdAndUser(@Param("id") String id, @Param("userId") String userId);

    /**
     * 未成功归档时软隐藏，保留未清理本地工作区原因。
     * 同时清空幂等键与请求摘要，并把原幂等键写入 ext.hidden_idempotency_key，
     * 以便同一幂等键再次创建时插入新行。
     */
    int hideUnarchived(@Param("id") String id,
                       @Param("userId") String userId,
                       @Param("reason") String reason);

    /** 所有子 Run 删除后，移除父子关系；待投递记录由外键级联删除。 */
    int deleteChildIntentsByRoot(@Param("rootRunId") String rootRunId);

    /** 零占用行不再阻止用户删除已结清的根 Run。 */
    int deleteEmptyTreeCapacityByRoot(@Param("rootRunId") String rootRunId);

    /**
     * 按用户与幂等键读回创建请求对应的 Run。
     *
     * <p>库里有「同一用户同键唯一」的部分唯一索引，所以最多只有一条；没有带键的 Run 时返回 null。</p>
     */
    AgentRun findByUserIdempotencyKey(@Param("userId") String userId,
                                      @Param("idempotencyKey") String idempotencyKey);

    AgentRun findByIdAndUserForDeployment(
            @Param("id") String id,
            @Param("userId") String userId,
            @Param("deploymentId") String deploymentId,
            @Param("laneTag") String laneTag);

    List<AgentRun> listByUser(@Param("userId") String userId,
                              @Param("status") AgentRunStatus status,
                              @Param("fromTime") OffsetDateTime fromTime,
                              @Param("limit") int limit,
                              @Param("offset") int offset);

    int countByUser(@Param("userId") String userId,
                    @Param("status") AgentRunStatus status,
                    @Param("fromTime") OffsetDateTime fromTime);

    int sumCompletedCreditsByUser(@Param("userId") String userId);

    /**
     * 归档专用步骤失败时写入轨迹不完整标记。使用 {@code COALESCE} 保留首次失败时间与原因码，
     * 不修改 {@code ext} 或 {@code updated_at}。
     *
     * @return 影响行数，必须等于 1
     */
    int markTraceIncomplete(@Param("id") String id, @Param("reasonCode") String reasonCode);

    /** 业务状态写入：条件只用 id + user + 精确原状态。 */
    int updateStatus(@Param("id") String id,
                     @Param("userId") String userId,
                     @Param("expectedStatus") AgentRunStatus expectedStatus,
                     @Param("status") AgentRunStatus status);

    int updateStatusWithTtl(@Param("id") String id,
                            @Param("userId") String userId,
                            @Param("expectedStatus") AgentRunStatus expectedStatus,
                            @Param("status") AgentRunStatus status,
                            @Param("ttlExpiresAt") OffsetDateTime ttlExpiresAt);

    int updatePlanJson(@Param("id") String id,
                       @Param("userId") String userId,
                       @Param("expectedStatus") AgentRunStatus expectedStatus,
                       @Param("planJson") String planJson);

    /**
     * 为新一轮计划原子分配代际。Run 行是权威，工作项最大代际只作为防回退下限。
     * 返回 null 表示 Run 状态、调用方读取的旧代际或者这条 Run 的服务所有权已经变化。
     *
     * <p>服务所有权在同一条语句里核对：开一轮新计划是 Run 级推进，只有现在还在服务这条 Run 的
     * 那个进程能做。先查租约再写，中间隔着租约到期与别人接管的时间窗。</p>
     */
    Integer advancePlanGeneration(@Param("id") String id,
                                  @Param("userId") String userId,
                                  @Param("expectedStatus") AgentRunStatus expectedStatus,
                                  @Param("expectedGeneration") int expectedGeneration,
                                  @Param("observedWorkItemGeneration") int observedWorkItemGeneration,
                                  @Param("ownerInstanceId") String ownerInstanceId,
                                  @Param("fencingToken") long fencingToken);

    /** 恢复路径唯一的 checkpoint 写入口：条件只用业务字段，不再按部署身份分叉。 */
    int updateExecutionCheckpoint(@Param("id") String id,
                                  @Param("userId") String userId,
                                  @Param("expectedStatus") AgentRunStatus expectedStatus,
                                  @Param("executionCheckpointJson") String executionCheckpointJson);

    /** CANCELING 遗留记录只处理到 CANCELED，不重新进入执行器（条件只用业务字段）。 */
    int completeStartupCancellation(@Param("id") String id,
                                    @Param("userId") String userId);

    /** 校验失败或达到自动重启上限时，按精确原状态原子写成可见失败（条件只用业务字段）。 */
    int failStartupRecovery(@Param("id") String id,
                            @Param("userId") String userId,
                            @Param("expectedStatus") AgentRunStatus expectedStatus,
                            @Param("lastError") String lastError);

    /**
     * 运行期读到无法归属到存活运行的记录时，把所属运行按读到的原状态原子写成失败并留原因码。
     * 状态在读取之后被控制面改过时影响 0 行，调用方不得重试、不得覆盖控制面的结果。
     */
    int failBadRecordRun(@Param("id") String id,
                         @Param("userId") String userId,
                         @Param("expectedStatus") AgentRunStatus expectedStatus,
                         @Param("lastError") String lastError);

    /** 统计本部署仍有未结束 Run 的数量；关闭时等待运行自然结束，不按部署代际区分。 */
    int countNonTerminalRunsForDeployment(@Param("deploymentId") String deploymentId);

    int updateExt(@Param("id") String id,
                  @Param("userId") String userId,
                  @Param("ext") String ext);

    /** 只保存相同根绑定下尚未确定或内容相同的提示词选择，保留其他运行扩展字段。 */
    int confirmPromptSelection(@Param("id") String id,
                               @Param("userId") String userId,
                               @Param("bindingJson") String bindingJson,
                               @Param("selectionJson") String selectionJson);

    /** 只保存相同根绑定下尚未确定或内容相同的覆盖正文冻结副本，保留其他运行扩展字段。 */
    int confirmFrozenPromptOverlay(@Param("id") String id,
                                   @Param("userId") String userId,
                                   @Param("bindingJson") String bindingJson,
                                   @Param("freezeJson") String freezeJson);

    /**
     * 形态冻结专属写入：一条语句写 form_experiment 与三个可选键（顶层提示词业务标识、调试覆盖标记、技能形态允许工具清单）。
     * 可选参数为空时不剔除旧键、不写空值；只对仍处于 RECEIVED 且绑定未变的根运行生效。
     */
    int confirmFormExperiment(@Param("id") String id,
                              @Param("userId") String userId,
                              @Param("bindingJson") String bindingJson,
                              @Param("formExperimentJson") String formExperimentJson,
                              @Param("promptBusinessName") String promptBusinessName,
                              @Param("debugOverrideJson") String debugOverrideJson,
                              @Param("allowedToolsJson") String allowedToolsJson);

    /** 使用上报字段合并补丁：按 usage_attempt_id 核对，usage_first_attempt_at 只在原值为空时兜底写入。 */
    int confirmFormExperimentUsage(@Param("id") String id,
                                   @Param("userId") String userId,
                                   @Param("usageAttemptId") String usageAttemptId,
                                   @Param("formPatchJson") String formPatchJson,
                                   @Param("firstAttemptAt") String firstAttemptAt);

    /** 上报入口第一步固化首次尝试时间：原值非空时不生效。 */
    int markUsageFirstAttempt(@Param("id") String id,
                              @Param("userId") String userId,
                              @Param("usageAttemptId") String usageAttemptId,
                              @Param("firstAttemptAt") String firstAttemptAt);

    /** 未受理创建被关闭：写入固定前缀的关闭原因并清除受理标记。 */
    int markUnacceptedCreateFailed(@Param("id") String id,
                                   @Param("userId") String userId,
                                   @Param("reason") String reason);

    /** 仅幂等读回路径使用：只关闭仍带 PENDING 受理标记的未受理运行。 */
    int markUnacceptedCreateFailedIfPending(@Param("id") String id,
                                            @Param("userId") String userId,
                                            @Param("reason") String reason);

    /** 清除受理标记：创建流程走完受理步骤后调用，受影响 0 行按失败处理。 */
    int markFormCreateAccepted(@Param("id") String id, @Param("userId") String userId);

    /** 补偿任务扫描：终态、根运行、使用状态 PENDING/UNCONFIRMED，按首次尝试时间做 7 天窗口。 */
    List<AgentRun> selectRootsWithPendingFormUsage(@Param("limit") int limit,
                                                   @Param("usageWindowStart") String usageWindowStart);

    /** 超期统计：首次尝试时间已固化且早于 7 天窗口、仍待上报的根数量。 */
    int countExpiredPendingFormUsage(@Param("usageWindowStart") String usageWindowStart);

    int updateSnapshot(@Param("id") String id,
                       @Param("userId") String userId,
                       @Param("status") AgentRunStatus status,
                       @Param("snapshotJson") String snapshotJson,
                       @Param("completed") boolean completed,
                       @Param("lastError") String lastError);

    /** 控制面专用：仅在 Run 状态未变化时更新非终态快照（条件只用业务字段）。 */
    int updateSnapshotIfStatus(@Param("id") String id,
                               @Param("userId") String userId,
                               @Param("expectedStatus") AgentRunStatus expectedStatus,
                               @Param("snapshotJson") String snapshotJson);

    /** 暂停专用原子写：旧状态、快照、WAITING 和 TTL 在同一条语句中核对（条件只用业务字段）。 */
    int pauseSnapshotWithTtl(@Param("id") String id,
                             @Param("userId") String userId,
                             @Param("expectedStatus") AgentRunStatus expectedStatus,
                             @Param("snapshotJson") String snapshotJson,
                             @Param("ttlExpiresAt") OffsetDateTime ttlExpiresAt);



    /**
     * 普通执行终态写入：执行线程读取时的原状态必须仍然匹配。
     * 暂停、取消或其他控制写先落库后，本方法返回 0，不覆盖控制结果。
     */
    int updateTerminalSnapshot(@Param("id") String id,
                               @Param("userId") String userId,
                               @Param("expectedStatus") AgentRunStatus expectedStatus,
                               @Param("status") AgentRunStatus status,
                               @Param("snapshotJson") String snapshotJson,
                               @Param("completed") boolean completed,
                               @Param("lastError") String lastError);

    int resetForResume(@Param("id") String id,
                       @Param("userId") String userId,
                       @Param("ttlExpiresAt") OffsetDateTime ttlExpiresAt);

    /**
     * 追问准入的数据库领取。只有 Run 仍完成且部署身份未变化时，才在写消息前转回待执行状态。
     */
    int admitFollowUpForDeployment(
            @Param("id") String id,
            @Param("userId") String userId,
            @Param("deploymentId") String deploymentId,
            @Param("laneTag") String laneTag,
            @Param("ttlExpiresAt") OffsetDateTime ttlExpiresAt);

    /**
     * 接管一条停在规划阶段的 Run：把「执行中」写回「已接收」，让它走现有的「已接收」规划路径。
     *
     * <p>只改状态与更新时间，计划代际、控制版本、调度器版本、部署泳道、存活期与计划正文都不动。
     * 语句内同时核对运行版本字段、当前代际的规划分段还没有提交结果、以及服务所有权仍属于调用方；
     * 任何一项不成立都影响 0 行，调用方回读后决定继续受理还是让出所有权留到下一轮。</p>
     */
    int restorePlanningForTakeover(@Param("id") String id,
                                   @Param("userId") String userId,
                                   @Param("deploymentId") String deploymentId,
                                   @Param("laneTag") String laneTag,
                                   @Param("planGeneration") int planGeneration,
                                   @Param("runControlVersion") long runControlVersion,
                                   @Param("schedulerVersion") String schedulerVersion,
                                   @Param("ownerInstanceId") String ownerInstanceId,
                                   @Param("fencingToken") long fencingToken);

    /**
     * 仅在当前 data-analysis observability 子树仍等于 expectedJson 时写入下一版。
     * expectedJson 为 null 表示该子树尚不存在；该 CAS 避免并发 recorder 丢失 attempt。
     */
    int casUpdateDataAnalysisObservability(@Param("id") String id,
                                           @Param("expectedJson") String expectedJson,
                                           @Param("nextJson") String nextJson);

    /** 高频 status 查询只读取 summary JSON，不加载 calls。 */
    String findDataAnalysisObservabilitySummaryJsonById(@Param("id") String id);

    /** result/full 查询读取完整 data-analysis observability 子树。 */
    String findDataAnalysisObservabilityJsonById(@Param("id") String id);

    /** 复合游标查询 (cursorTime, cursorRunId)，防止同秒超批永久漏扫。 */
    List<AgentRun> listByStatusAndUpdatedAfterComposite(
            @Param("statuses") List<AgentRunStatus> statuses,
            @Param("cursorTime") OffsetDateTime cursorTime,
            @Param("cursorRunId") String cursorRunId,
            @Param("limit") int limit);

    /**
     * 根据 run ID 和用户 ID 删除指定的 Agent Run。
     * <p>
     * 说明：
     * <ul>
     *   <li>此删除为物理删除，直接从数据库移除记录</li>
     *   <li>必须同时匹配 id 和 user_id，防止用户删除他人的 run</li>
     * </ul>
     *
     * @param id     run 的唯一标识 ID
     * @param userId 用户 ID，用于权限校验
     * @return 实际删除的记录数（成功为 1，未找到匹配记录为 0）
     */
    int deleteByIdAndUser(@Param("id") String id, @Param("userId") String userId);

    // ===== 长工具上下文切换：durable anchor、结果接管与恢复租约 =====
    // 以下方法是跨线程、跨进程恢复的数据库仲裁面。返回 0 不是普通“没更新”，而是调用者已经失去
    // 对该 operation/status/token/version 的所有权；上层必须停止，不能靠无条件 update 强行覆盖。


    /**
     * 条件更新 Run 状态：只有当前状态等于 expectedStatus 时才更新。
     * 返回 1 表示获得状态变更权；0 表示其他 finalizer、控制请求或恢复者已经获胜。
     */
    int casUpdateStatus(@Param("id") String id,
                        @Param("newStatus") AgentRunStatus newStatus,
                        @Param("expectedStatus") AgentRunStatus expectedStatus);




}
