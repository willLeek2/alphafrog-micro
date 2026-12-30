package world.willfrog.agent.platform.service;

import world.willfrog.agent.platform.childrun.ChildRunMemberIdentity;
import world.willfrog.agent.platform.childrun.ChildRunControlBinding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.idempotency.RunIdempotencyConflictException;
import world.willfrog.agent.platform.idempotency.RunRequestDigest;
import world.willfrog.agent.platform.idempotency.RunRequestFingerprint;
import world.willfrog.agent.platform.idempotency.RunUnacceptedCreateClosedException;
import world.willfrog.agent.platform.coordination.RunCoordinationStore;
import world.willfrog.agent.platform.backtest.BacktestSceneCapabilityComposer;
import world.willfrog.agent.platform.backtest.BacktestSceneSupport;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.form.FormArchitecture;
import world.willfrog.agent.platform.form.FormExperimentCoordinator;
import world.willfrog.agent.platform.form.FormExperimentException;
import world.willfrog.agent.platform.form.FormExperimentUsageReporter;
import world.willfrog.agent.platform.form.FormToolPolicy;
import world.willfrog.agent.platform.form.FreezeOutcome;
import world.willfrog.agent.platform.form.PendingRunEvent;
import world.willfrog.agent.platform.form.RootFormLock;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLease;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.entity.WorkspaceArchiveVersion;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchiveVersionMapper;
import world.willfrog.agent.platform.model.AgentRunEventEnvelope;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.prompt.PromptRunSelection;
import world.willfrog.agent.platform.prompt.PromptSelectionCoordinator;
import world.willfrog.agent.platform.experiment.ExperimentRunPreparation;
import world.willfrog.agent.platform.experiment.ExperimentRunBindingStore;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.workflow.PlanExecutionMode;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
/**
 * Agent 运行事件服务。
 * <p>
 * 职责：
 * 1. 创建 run 并写入初始事件；
 * 2. 对 run 生命周期事件进行持久化；
 * 3. 提供 ext 字段中常用业务字段的读取能力；
 * 4. 使用 Redis 原子序号保证同一 run 的事件顺序。
 *
 * <h3>事件流与 ext 字段</h3>
 * 每个 Agent Run 在 DB 中除了主表 {@code agent_run} 还有事件表 {@code agent_run_event}。
 * <ul>
 *   <li>主表 {@code ext} 字段存 run 级 JSON 配置(model_name / endpoint_name / debug_mode /
 *       stage_config_json / context_json 等),供后续执行环节读取。</li>
 *   <li>事件流默认写入 Redis ZSET（{@code agent:run:events:<runId>}，TTL 7 天）；
 *       seq 通过 Redis INCR 原子生成。过渡期仍双写 {@code agent_run_event} 表，
 *       读路径 Redis 无数据时回退 DB；DB 落库将在不久后删除。</li>
 * </ul>
 *
 * <h3>ext 字段提取方法集</h3>
 * 大量 {@code extractXxx(String extJson)} 方法都遵循统一约定:解析 JSON,缺失/异常返回安全默认值,
 * 避免单个字段问题阻塞 run 执行。execution mode 是会改变 executor 与恢复语义的契约字段，
     * 因此它例外地对未知值失败即关闭。多数方法还兼容 ext 顶层 / context_json 嵌套两种位置,
 * 同时兼容 camelCase / snake_case 两种命名。
 *
 * <h3>TTL 管理</h3>
 * - {@link #nextTtlExpiresAt()} 计算正常执行的 run TTL(默认 60 分钟)
 * - {@link #nextInterruptedExpiresAt()} 计算中断状态(FAILED/WAITING/CANCELED)的延长 TTL,
 *   允许用户在更长时间窗口内查询失败原因
 */
public class AgentRunEventService {

    /** Redis 事件序号 key 前缀,完整 key 为 {@code agent:run:event_seq:<runId>} */
    private static final String EVENT_SEQ_KEY_PREFIX = "agent:run:event_seq:";
    private static final Set<String> RECOVERABLE_ARCHIVE_STATUSES = Set.of("READY", "PARTIAL");
    /** 最终回答实时推流抢占键前缀：同一运行同一时间只允许一个 worker 推流。 */
    private static final String ANSWER_STREAM_CLAIM_KEY_PREFIX = "agent:answer_stream:claim:";
    private static final Duration ANSWER_STREAM_CLAIM_TTL = Duration.ofSeconds(300);
    private static final Duration ANSWER_STREAM_CLAIM_RENEW_INTERVAL = Duration.ofSeconds(60);
    private static final RedisScript<Long> RELEASE_ANSWER_STREAM_CLAIM_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);
    private static final RedisScript<Long> RENEW_ANSWER_STREAM_CLAIM_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end",
            Long.class);
    /** 周期续期的单线程守护池：只有持有推流键的最终回答才会使用。 */
    private static final ScheduledExecutorService ANSWER_STREAM_CLAIM_RENEWER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "answer-stream-claim-renewer");
                thread.setDaemon(true);
                return thread;
            });

    /** Redis live 事件频道前缀,完整 channel 为 {@code agent:events:<runId>} */
    public static final String EVENT_CHANNEL_PREFIX = "agent:events:";

    /** run 主表读写。 */
    private final AgentRunMapper runMapper;
    /** run 事件表读写（过渡期双写，将删除）。 */
    private final AgentRunEventMapper eventMapper;
    /** run 事件 Redis 持久化（默认读写路径）。 */
    private final AgentRunEventRedisStore eventRedisStore;
    /** JSON 序列化/反序列化工具。 */
    private final ObjectMapper objectMapper;
    /** Redis 客户端：用于事件序号原子递增。 */
    private final StringRedisTemplate redisTemplate;
    /** 本地 llm/runtim 配置加载器。 */
    private final AgentLlmLocalConfigLoader llmLocalConfigLoader;
    /** 消息服务:用于在 run 创建时写入初始用户消息 */
    private final AgentMessageService messageService;
    /** 提示词服务：用于在 run 创建时快照当前 dataFreshness */
    private final AgentPromptService agentPromptService;
    /** 创建、执行和恢复共同使用原根的实验绑定与真实提示词选择。 */
    @Autowired
    private ExperimentRunPreparation experimentRunPreparation;

    /** 事务管理器：Run 主记录与它的事件必须在同一条事务里落库 */
    private final PlatformTransactionManager transactionManager;
    /**
     * 共享候选资格表：三个版本的调度器共用一份候选，资格行是「这条 Run 排在里面」的凭据。
     *
     * <p>它必须与 Run 同时出现，所以写在创建那条事务里；放在这个类里而不是别处，是因为
     * Run 主记录只有这一处插入点。</p>
     */
    private final RunCoordinationStore coordinationStore;
    /** 新建 Run 时领取与让出服务所有权。 */
    private final RunServiceLeaseStore leaseStore;
    /** 本进程的持有者标识：领取与让出服务所有权都用它认人。 */
    private final ProcessInstanceIdentity instanceIdentity;
    /** 子运行控制编号的解析入口；生产默认实现永远返回空。 */
    private final ChildRunControlBinding childRunControlBinding;

    /** 现有事件与归档写入的独立事务 Bean。 */
    private final AgentRunEventPersistService persistService;

    /**
     * 归档版本表查询。创建 Run 时核验恢复来源并冻结真实对象路径；
     * 未请求恢复时不会访问。
     */
    @Autowired(required = false)
    private WorkspaceArchiveVersionMapper workspaceArchiveVersionMapper;

    /**
     * 形态冻结协调器（方案 1.4 步骤 4）。生产由容器注入；直接构造本类的单元测试未注入时按旧形态处理。
     */
    @Autowired(required = false)
    private FormExperimentCoordinator formExperimentCoordinator;

    /**
     * 使用上报器（方案 3.6）：创建失败收尾第三段同步上报一次，以及冻结记录未写库时的内存重载。
     */
    @Autowired(required = false)
    private FormExperimentUsageReporter formExperimentUsageReporter;

    /**
     * 旧参数构造重载：直接构造本类的测试与调用方不提供子运行控制绑定，按「普通请求」处理。
     */
    public AgentRunEventService(AgentRunMapper runMapper,
                                AgentRunEventMapper eventMapper,
                                AgentRunEventRedisStore eventRedisStore,
                                ObjectMapper objectMapper,
                                StringRedisTemplate redisTemplate,
                                AgentLlmLocalConfigLoader llmLocalConfigLoader,
                                AgentMessageService messageService,
                                AgentPromptService agentPromptService,
                                PlatformTransactionManager transactionManager,
                                RunCoordinationStore coordinationStore,
                                RunServiceLeaseStore leaseStore,
                                ProcessInstanceIdentity instanceIdentity) {
        this(runMapper, eventMapper, eventRedisStore, objectMapper, redisTemplate,
                llmLocalConfigLoader, messageService, agentPromptService, transactionManager,
                coordinationStore, leaseStore, instanceIdentity, ChildRunControlBinding.NONE);
    }

    /**
     * 测试与省略持久化 Bean 的构造：内部用同一组依赖组装 {@link AgentRunEventPersistService}。
     */
    public AgentRunEventService(AgentRunMapper runMapper,
                                AgentRunEventMapper eventMapper,
                                AgentRunEventRedisStore eventRedisStore,
                                ObjectMapper objectMapper,
                                StringRedisTemplate redisTemplate,
                                AgentLlmLocalConfigLoader llmLocalConfigLoader,
                                AgentMessageService messageService,
                                AgentPromptService agentPromptService,
                                PlatformTransactionManager transactionManager,
                                RunCoordinationStore coordinationStore,
                                RunServiceLeaseStore leaseStore,
                                ProcessInstanceIdentity instanceIdentity,
                                ChildRunControlBinding childRunControlBinding) {
        this(runMapper, eventMapper, eventRedisStore, objectMapper, redisTemplate,
                llmLocalConfigLoader, messageService, agentPromptService, transactionManager,
                coordinationStore, leaseStore, instanceIdentity, childRunControlBinding, null);
    }

    /**
     * 生产注入用的构造函数。
     *
     * <p>标在参数最全的这个上，让容器走带持久化 Bean 的版本。</p>
     */
    @Autowired
    public AgentRunEventService(AgentRunMapper runMapper,
                                AgentRunEventMapper eventMapper,
                                AgentRunEventRedisStore eventRedisStore,
                                ObjectMapper objectMapper,
                                StringRedisTemplate redisTemplate,
                                AgentLlmLocalConfigLoader llmLocalConfigLoader,
                                AgentMessageService messageService,
                                AgentPromptService agentPromptService,
                                PlatformTransactionManager transactionManager,
                                RunCoordinationStore coordinationStore,
                                RunServiceLeaseStore leaseStore,
                                ProcessInstanceIdentity instanceIdentity,
                                ChildRunControlBinding childRunControlBinding,
                                AgentRunEventPersistService persistService) {
        this.runMapper = runMapper;
        this.eventMapper = eventMapper;
        this.eventRedisStore = eventRedisStore;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
        this.llmLocalConfigLoader = llmLocalConfigLoader;
        this.messageService = messageService;
        this.agentPromptService = agentPromptService;
        this.transactionManager = transactionManager;
        this.coordinationStore = coordinationStore;
        this.leaseStore = leaseStore;
        this.instanceIdentity = instanceIdentity;
        this.childRunControlBinding = childRunControlBinding;
        this.persistService = persistService != null
                ? persistService
                : new AgentRunEventPersistService(runMapper, eventMapper, transactionManager, objectMapper);
    }

    /** Run 正常生命周期 TTL(分钟),默认 60 分钟,过期后视为 EXPIRED */
    @Value("${agent.run.ttl-minutes:60}")
    private int ttlMinutes;

    /** Run 中断状态(FAILED/WAITING/CANCELED)的额外 TTL(天),供查询失败原因用 */
    @Value("${agent.run.interrupted-ttl-days:7}")
    private int interruptedTtlDays;

    /** Checkpoint 协议版本,写入 ext 用于未来兼容性升级 */
    @Value("${agent.run.checkpoint-version:v2}")
    private String checkpointVersion;

    /** 热配置缺省时的 Python 持久工作区开关；新 Run 创建时读取当下生效值。 */
    @Value("${agent.python-workspace.enabled:false}")
    private boolean pythonWorkspaceEnabled;

    /** 新根运行采用的整组提示词实验，创建时冻结到根记录。 */
    @Value("${agent.llm.prompt-set-experiment-id:}")
    private String promptSetExperimentId;

    /** 新建 Run 领取服务所有权时的有效期（秒），使用时最短按 1 秒收成 Duration。 */
    @Value("${agent.langchain.dual-pool.service-lease-ttl-seconds:120}")
    private long serviceLeaseTtlSeconds;

    @PostConstruct
    void logPythonWorkspaceSetting() {
        log.info("Python 持久工作区新 Run 应用配置默认值: enabled={}", pythonWorkspaceEnabled);
    }

    /**
     * 创建并冻结部署身份。调用方只能传入当前服务实例已经验证过的可信值。
     *
     * <p>这个重载不接收调度器版本，固定按 {@link SchedulerVersion#DEFAULT_FOR_EXISTING_ROWS}
     * （{@code DUAL_POOL_V2}）创建。读取了调度器版本开关的调用方走带版本的重载。</p>
     */
    public RunCreation createRun(String userId,
                              String message,
                              String contextJson,
                              String idempotencyKey,
                              String modelName,
                              String endpointName,
                              boolean captureLlmRequests,
                              String provider,
                              int plannerCandidateCount,
                              boolean debugMode,
                              String stageConfigJson,
                              String deploymentId,
                              String deploymentGenerationId,
                              boolean generateArtifacts,
                              boolean isAdmin) {
        return createRun(userId, message, contextJson, idempotencyKey, modelName, endpointName,
                captureLlmRequests, provider, plannerCandidateCount, debugMode, stageConfigJson,
                deploymentId, deploymentGenerationId, null, generateArtifacts, isAdmin);
    }

    public RunCreation createRun(String userId,
                              String message,
                              String contextJson,
                              String idempotencyKey,
                              String modelName,
                              String endpointName,
                              boolean captureLlmRequests,
                              String provider,
                              int plannerCandidateCount,
                              boolean debugMode,
                              String stageConfigJson,
                              String deploymentId,
                              String deploymentGenerationId,
                              String laneTag,
                              boolean generateArtifacts,
                              boolean isAdmin) {
        return createRun(userId, message, contextJson, idempotencyKey, modelName, endpointName,
                captureLlmRequests, provider, plannerCandidateCount, debugMode, stageConfigJson,
                deploymentId, deploymentGenerationId, laneTag,
                SchedulerVersion.DEFAULT_FOR_EXISTING_ROWS.name(), generateArtifacts, isAdmin, null);
    }

    /**
     * 创建 Run 并显式冻结调度器版本。
     *
     * <p>调用方在创建入口读「此后新 Run 用哪个版本」的开关，把这个值传进来。取值在这里用
     * {@link SchedulerVersion#fromWire(String)} 解析：认不出的取值直接抛
     * {@link world.willfrog.agent.platform.workitem.UnknownSchedulerVersionException}，失败关闭，
     * 不落回历史版本。这个值只影响此后新建的 Run；存量 Run 与追问始终按库里已经冻结的取值路由。</p>
     *
     * <p>带幂等键时按用户范围内的键去重：同一个键配同一个请求摘要读回原来那条 Run，配不同摘要抛
     * {@link RunIdempotencyConflictException}，两种情况都不会新建第二条 Run。读回发生在写任何东西之前，
     * 所以重复提交不会多出事件、消息或提示词快照。</p>
     */
    public RunCreation createRun(String userId,
                              String message,
                              String contextJson,
                              String idempotencyKey,
                              String modelName,
                              String endpointName,
                              boolean captureLlmRequests,
                              String provider,
                              int plannerCandidateCount,
                              boolean debugMode,
                              String stageConfigJson,
                              String deploymentId,
                              String deploymentGenerationId,
                              String laneTag,
                              String schedulerVersion,
                              boolean generateArtifacts,
                              boolean isAdmin) {
        return createRun(userId, message, contextJson, idempotencyKey, modelName, endpointName,
                captureLlmRequests, provider, plannerCandidateCount, debugMode, stageConfigJson,
                deploymentId, deploymentGenerationId, laneTag, schedulerVersion, generateArtifacts,
                isAdmin, null, null, null);
    }

    /**
     * 创建 Run 并写入角色权限快照。{@code capabilitySnapshot} 来自创建入口当时解析的账号权限；
     * 追问会按最新角色刷新同一组键，子运行直接继承父运行扩展字段里的这份清单。
     */
    public RunCreation createRun(String userId,
                              String message,
                              String contextJson,
                              String idempotencyKey,
                              String modelName,
                              String endpointName,
                              boolean captureLlmRequests,
                              String provider,
                              int plannerCandidateCount,
                              boolean debugMode,
                              String stageConfigJson,
                              String deploymentId,
                              String deploymentGenerationId,
                              String laneTag,
                              String schedulerVersion,
                              boolean generateArtifacts,
                              boolean isAdmin,
                              Map<String, Object> capabilitySnapshot) {
        return createRun(userId, message, contextJson, idempotencyKey, modelName, endpointName,
                captureLlmRequests, provider, plannerCandidateCount, debugMode, stageConfigJson,
                deploymentId, deploymentGenerationId, laneTag, schedulerVersion, generateArtifacts,
                isAdmin, capabilitySnapshot, null, null);
    }

    public RunCreation createRun(String userId,
                              String message,
                              String contextJson,
                              String idempotencyKey,
                              String modelName,
                              String endpointName,
                              boolean captureLlmRequests,
                              String provider,
                              int plannerCandidateCount,
                              boolean debugMode,
                              String stageConfigJson,
                              String deploymentId,
                              String deploymentGenerationId,
                              String laneTag,
                              String schedulerVersion,
                              boolean generateArtifacts,
                              boolean isAdmin,
                              Map<String, Object> capabilitySnapshot,
                              String workspaceRestoreVersionId,
                              String workspaceRestoreLogicalWorkspaceId) {
        SchedulerVersion frozenSchedulerVersion = SchedulerVersion.fromWire(schedulerVersion);
        String normalizedIdempotencyKey = normalizeIdempotencyKey(idempotencyKey);
        String requestDigest = normalizedIdempotencyKey == null ? null : RunRequestDigest.digest(
                new RunRequestFingerprint(userId, message, contextJson, modelName, endpointName,
                        provider, captureLlmRequests, plannerCandidateCount, debugMode,
                        generateArtifacts, stageConfigJson,
                        blankToNull(workspaceRestoreVersionId),
                        blankToNull(workspaceRestoreLogicalWorkspaceId)),
                objectMapper);
        if (normalizedIdempotencyKey != null) {
            AgentRun existing = runMapper.findByUserIdempotencyKey(userId, normalizedIdempotencyKey);
            if (existing != null) {
                log.info("[AgentRunEventService] 幂等键命中，读回原来的 Run: userId={}, runId={}",
                        userId, existing.getId());
                return new RunCreation(
                        reprojectReceivedFact(handleIdempotentReadback(existing, requestDigest, userId)), false);
            }
        }
        log.info("[AgentRunEventService] 创建 Run: userId={}, stageConfigJson={}, isAdmin={}, schedulerVersion={}",
                userId, stageConfigJson, isAdmin, frozenSchedulerVersion);
        // 软隐藏会清空幂等键，同一幂等键再次创建走插入路径，得到新的 runId。
        String runId = java.util.UUID.randomUUID().toString().replace("-", "");

        // ── 构建 ext 字段:聚合所有 run 级配置 ──
        Map<String, Object> ext = new HashMap<>();
        ext.put("user_goal", message);
        ext.put("context_json", contextJson == null ? "" : contextJson);
        ext.put("idempotency_key", idempotencyKey == null ? "" : idempotencyKey);
        ext.put("model_name", modelName == null ? "" : modelName);
        ext.put("endpoint_name", endpointName == null ? "" : endpointName);
        ext.put("capture_llm_requests", captureLlmRequests);
        ext.put("debug_mode", debugMode);
        ext.put("provider", provider == null ? "" : provider.trim());
        if (plannerCandidateCount > 0) {
            ext.put("planner_candidate_count", plannerCandidateCount);
        }
        ext.put("checkpoint_version", resolveCheckpointVersion());
        ext.put("python_workspace_enabled", resolvePythonWorkspaceEnabled());
        ext.put(PromptSelectionCoordinator.REFERENCE_DATE_FIELD, LocalDate.now().toString());
        ext.put(PromptSelectionCoordinator.EXPERIMENT_ID_FIELD, resolvePromptSetExperimentId());
        ext.put(ExperimentRunBindingStore.CONTEXT_FIELD, experimentRunPreparation.freezeContext(runId));
        // 落 admin 旁路信号，供历史运行和 credit 旁路继续读取；行情库查询优先看 allowed_tools。
        ext.put("is_admin", isAdmin);
        world.willfrog.agent.platform.capability.RunCapabilitySnapshot.mergeSnapshot(ext, capabilitySnapshot);
        ext.put("turn_generation", 1);
        // 受理标记：创建尚未走完受理流程时为 PENDING，步骤 8 用专属语句清除；关闭与幂等读回都靠它区分
        // 「尚未受理就被关闭」与「已受理后执行失败」。
        ext.put(RootFormLock.FORM_CREATE_STATE, RootFormLock.CREATE_STATE_PENDING);
        ext.put("generate_artifacts", generateArtifacts);
        FrozenWorkspaceRestore frozenRestore = freezeWorkspaceRestore(
                userId, workspaceRestoreVersionId, workspaceRestoreLogicalWorkspaceId);
        if (frozenRestore != null) {
            ext.put("workspace_restore_version_id", frozenRestore.versionId());
            ext.put("workspace_restore_parent_version_id", frozenRestore.versionId());
            ext.put("workspace_restore_logical_workspace_id", frozenRestore.logicalWorkspaceId());
            ext.put("workspace_restore_object_key", frozenRestore.objectKey());
            ext.put("workspace_restore_sha256", frozenRestore.archiveSha256());
        }
        if (stageConfigJson != null && !stageConfigJson.isBlank()) {
            try {
                // 存储为 JSON 对象而非字符串，便于后续解析
                ext.put("stage_config_json", objectMapper.readTree(stageConfigJson));
                log.info("[AgentRunEventService] stage_config_json 已存入 ext: {}", stageConfigJson);
            } catch (Exception e) {
                // 解析失败时保留原始字符串,后续解析时按字符串再 fallback 一次
                log.warn("[AgentRunEventService] 解析 stage_config_json 失败，存储为原始字符串: {}", e.getMessage());
                ext.put("stage_config_json", stageConfigJson);
            }
        } else {
            log.warn("[AgentRunEventService] stageConfigJson 为空，未存入 ext");
        }

        /*
         * execution mode 是 Run 创建契约，不是 pipeline 的本地猜测。
         * 创建时立即做严格、统一的规范化，后续 planner / executor / 事件都只读取这份冻结值。
         * 缺省写成 AUTO；非法值在插入 Run 前拒绝，避免留下一条无法可靠执行的半成品记录。
         */
        PlanExecutionMode executionMode = parseExecutionMode(extractExecutionModeFromContext(contextJson));
        ext.put("execution_mode", executionMode.name());

        world.willfrog.agent.platform.debug.DebugObservabilityRequest debugObservability =
                world.willfrog.agent.platform.debug.DebugObservabilityRequest.parseContextJson(contextJson, objectMapper);
        if (debugObservability.enabled()) {
            ext.put(world.willfrog.agent.platform.debug.DebugObservabilityRequest.EXT_KEY, debugObservability.toExtMap());
        }

        // 快照当前数据时效配置（run 启动时冻结，保证 run 内 dataFreshness 语义一致）
        AgentLlmProperties.DataFreshness freshness = agentPromptService.snapshotDataFreshness();
        if (freshness != null) {
            Map<String, String> freshnessMap = new HashMap<>();
            freshnessMap.put("start_date", freshness.getStartDate());
            freshnessMap.put("end_date", freshness.getEndDate());
            freshnessMap.put("as_of_date", freshness.getAsOfDate());
            freshnessMap.put("description", freshness.getDescription());
            ext.put("data_freshness", freshnessMap);
        }

        // ── 构建 run 实体并写入 DB ──
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setUserId(userId);
        run.setDeploymentId(DeploymentIdentity.requireDeploymentId(deploymentId));
        run.setDeploymentGenerationId(
                DeploymentIdentity.requireActiveGenerationId(deploymentGenerationId));
        run.setLaneTag(normalizeLaneTag(laneTag));
        // 调度器版本在这里一次写死：整次运行只由认识该版本的一种调度器实现消费
        run.setSchedulerVersion(frozenSchedulerVersion.name());
        run.setPlanGeneration(-1);
        run.setRunControlVersion(0L);
        run.setStatus(AgentRunStatus.RECEIVED);
        run.setCurrentStep(0);
        run.setMaxSteps(12);
        run.setPlanJson("{}");
        run.setSnapshotJson("{}");
        run.setLastError(null);
        run.setTtlExpiresAt(OffsetDateTime.now().plusMinutes(ttlMinutes));
        run.setExt(writeJson(ext));
        run.setExecutionCheckpointJson("{}");
        run.setRestartAttempt(0);

        run.setIdempotencyKey(normalizedIdempotencyKey);
        run.setRequestDigest(requestDigest);
        // Run 主记录与 RUN_RECEIVED 事件在同一条事务里落库：进程恰好在两者之间退出时，库里不会留下
        // 「有 Run、没有接收事实」的半成品——那种记录会被幂等重试直接读回，缺失的事实再也没人补。
        try {
            rootCreationTransactionTemplate().execute(status -> {
                runMapper.insert(run);
                String persistedId = run.getId();
                // 排进共享候选与创建同一条事务：资格行缺了，这条 Run 在候选里就没有位置，
                // 而候选是三个版本共用的唯一入口——旧版本的 Run 也没有第二条路会来补它。
                // 与版本无关：记的是这条 Run 自己冻结的版本，新建的每一条都在候选里。
                if (!coordinationStore.ensure(persistedId)) {
                    log.warn("这条 Run 建出来却没有排进共享候选，需要人看一眼: runId={}", persistedId);
                }
                // 领取服务所有权与创建同一条事务：拿不到就整次回滚，库里不留下无人认领的 Run。
                if (leaseStore.acquire(persistedId, instanceIdentity.value(), serviceLeaseTtl()).isEmpty()) {
                    throw new IllegalStateException(
                            "创建 Run 时没有拿到服务所有权，整次创建回滚：runId=" + persistedId);
                }
                // 接收事实与 Run 主记录同一条事务：归档与投影由持久化 Bean 在本事务内注册。
                return persistNewEvent(userId, persistedId, "RUN_RECEIVED", ext);
            });
        } catch (DuplicateKeyException duplicate) {
            // 同一瞬间两个请求带着同一个键一起进来：唯一索引只放行一条，另一条在这里读回同一个 Run。
            if (normalizedIdempotencyKey == null) {
                throw duplicate;
            }
            AgentRun raced = runMapper.findByUserIdempotencyKey(userId, normalizedIdempotencyKey);
            if (raced != null) {
                log.info("[AgentRunEventService] 幂等键并发命中，读回先写入的那条 Run: userId={}, runId={}",
                        userId, raced.getId());
                return new RunCreation(
                        reprojectReceivedFact(requireSameRequestDigest(raced, requestDigest, userId)), false);
            }
            // 唯一索引报的是别的冲突（例如主键重复），这种情况不能猜，原样抛出。
            throw duplicate;
        }
        runId = run.getId();

        // 写入首条用户消息（initial）。它不在上面那条事务里，写失败只记日志：这是明确保留的
        // 用户可见缺口——Run 已经可执行，而首条用户消息可能缺失。
        try {
            messageService.createInitialMessage(runId, message);
        } catch (Exception e) {
            // 消息写入失败不影响主流程，仅记录日志
            log.warn("Failed to create initial message for runId={}, but continuing: {}", runId, e.getMessage());
        }

        // 步骤 4 到步骤 8 放进同一个 try 块：任何失败都走统一的创建失败收尾（三段各自 try/catch、互不阻断）。
        FreezeOutcome freezeOutcome = null;
        RuntimeException preparationFailure = null;
        try {
            freezeOutcome = freezeRootForm(runId, userId);
            confirmFormExperimentOrThrow(runId, userId, ext, freezeOutcome);
            appendPendingEvents(runId, userId, freezeOutcome);
            try {
                prepareExperimentRunContext(runId);
            } catch (RuntimeException failure) {
                preparationFailure = failure;
                throw failure;
            }
            int accepted = runMapper.markFormCreateAccepted(runId, userId);
            if (accepted <= 0) {
                throw new IllegalStateException("运行受理标记未能写入，创建未完成: runId=" + runId);
            }
        } catch (RuntimeException failure) {
            cleanupFailedCreate(runId, userId, failure, freezeOutcome, preparationFailure);
            throw failure;
        }

        // 重新查询返回,保证字段(自增 id、created_at 等)是 DB 最终视图
        AgentRun persisted = runMapper.findByIdAndUserForDeployment(
                runId, userId, run.getDeploymentId(), run.getLaneTag());
        if (persisted == null) {
            throw new IllegalStateException("Run 刚刚写入却读不回来：runId=" + runId);
        }
        return new RunCreation(persisted, true);
    }

    /** 执行和恢复在任何模型调用之前读取原根已提交的真实选择。 */
    public PromptRunSelection prepareExperimentRunContext(String runId) {
        return experimentRunPreparation.ensurePrepared(runId);
    }

    /**
     * 一次创建请求的结果。
     *
     * <p>{@code created} 区分「这次真的建了一条新 Run」与「幂等键命中，读回原来那条」。调用方只有拿到
     * 新建的那条才允许准入与启动：读回的 Run 已经在别处跑着，再启动一次会让同一次请求执行两遍。</p>
     */
    public record RunCreation(AgentRun run, boolean created) {
    }

    /**
     * 把还没被受理的新建 Run 关掉：状态从 RECEIVED 改成 FAILED，并让出本进程持有的服务所有权。
     *
     * <p>已经不是 RECEIVED 的，这一步改不动，返回 false。这是幂等关闭：第二次进来不会再写事件、
     * 也不会再让出一次所有权。</p>
     *
     * @return 这次把状态从 RECEIVED 改成了 FAILED 时为 true；本来就已经关掉则为 false
     */
    public boolean closeUnacceptedCreate(String runId, String userId, String reason) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(reason, "reason");
        // 事务边界：类内自调用加 @Transactional 不生效，这里显式用事务模板（传播级别 REQUIRED）包住
        // 「标记失败 + 追加 RUN_ENQUEUE_FAILED + 释放服务所有权」三步；任一步抛错整体回滚。
        return Boolean.TRUE.equals(transactionTemplate().execute(status ->
                closeUnacceptedCreateInTransaction(runId, userId, reason, false)));
    }

    /**
     * 幂等读回路径专用的关闭：只关闭仍带 PENDING 受理标记的未受理运行（已受理的运行受影响 0 行，不会被误关）。
     */
    boolean closeUnacceptedCreateForReadback(String runId, String userId, String reason) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(reason, "reason");
        return Boolean.TRUE.equals(transactionTemplate().execute(status ->
                closeUnacceptedCreateInTransaction(runId, userId, reason, true)));
    }

    private boolean closeUnacceptedCreateInTransaction(String runId, String userId, String reason, boolean requirePending) {
        int updated = requirePending
                ? runMapper.markUnacceptedCreateFailedIfPending(runId, userId, reason)
                : runMapper.markUnacceptedCreateFailed(runId, userId, reason);
        if (updated == 0) {
            return false;
        }
        append(runId, userId, "RUN_ENQUEUE_FAILED", Map.of(
                "engine", "agentLangchainService",
                "reason", reason));
        releaseOwnedServiceLease(runId);
        return true;
    }

    private void releaseOwnedServiceLease(String runId) {
        leaseStore.find(runId)
                .filter(lease -> instanceIdentity.value().equals(lease.ownerInstanceId())
                        && lease.fencingToken() > 0)
                .ifPresent(lease -> leaseStore.release(
                        runId, lease.ownerInstanceId(), lease.fencingToken()));
    }

    /**
     * 入口幂等读回：指纹一致后区分「已关闭的未受理创建」「共享受理标记约束的未受理残留」「正常读回」。
     */
    private AgentRun handleIdempotentReadback(AgentRun existing, String requestDigest, String userId) {
        AgentRun verified = requireSameRequestDigest(existing, requestDigest, userId);
        if (verified.getStatus() == AgentRunStatus.FAILED) {
            String closedMessage = closedCreateFailureMessage(verified.getLastError());
            if (closedMessage != null) {
                throw new RunUnacceptedCreateClosedException(closedMessage);
            }
            return verified;
        }
        if (verified.getStatus() != AgentRunStatus.RECEIVED || !isCreateStatePending(verified.getExt())) {
            return verified;
        }
        // RECEIVED 且仍带 PENDING 受理标记：先判定「确实无人创建」才重新关闭。
        String runId = verified.getId();
        boolean leaseActive;
        try {
            RunServiceLease lease = leaseStore.find(runId).orElse(null);
            leaseActive = lease != null && !lease.expiredAt(OffsetDateTime.now());
        } catch (RuntimeException leaseFailure) {
            log.warn("幂等读回判定服务所有权租约失败，按仍可能有创建方处理: runId={}, error={}",
                    runId, leaseFailure.getMessage());
            leaseActive = true;
        }
        if (leaseActive) {
            return verified;
        }
        boolean closed = closeUnacceptedCreateForReadback(runId, userId, "上一次创建未完成受理");
        if (closed) {
            throw new RunUnacceptedCreateClosedException(closedCreateFailureMessage(
                    FormExperimentCoordinator.UNACCEPTED_CREATE_CLOSED_PREFIX + "上一次创建未完成受理"));
        }
        AgentRun reread = runMapper.findByIdAndUser(runId, userId);
        if (reread == null) {
            return verified;
        }
        if (reread.getStatus() == AgentRunStatus.FAILED) {
            String closedMessage = closedCreateFailureMessage(reread.getLastError());
            if (closedMessage != null) {
                throw new RunUnacceptedCreateClosedException(closedMessage);
            }
        }
        return reread;
    }

    private static String closedCreateFailureMessage(String lastError) {
        if (lastError == null) {
            return null;
        }
        String prefix = FormExperimentCoordinator.UNACCEPTED_CREATE_CLOSED_PREFIX;
        if (!lastError.startsWith(prefix)) {
            return null;
        }
        String reason = lastError.substring(prefix.length()).trim();
        if (reason.isEmpty()) {
            reason = "未知原因";
        }
        return "相同幂等键的上一次创建已失败关闭：" + reason + "，请重新发起新的请求";
    }

    private boolean isCreateStatePending(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return false;
        }
        try {
            JsonNode ext = RootFormLock.parseExtNode(objectMapper, extJson);
            return RootFormLock.CREATE_STATE_PENDING.equals(RootFormLock.formCreateState(ext));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 创建流程步骤 4 到步骤 8 与统一失败收尾
    // ------------------------------------------------------------------

    private FreezeOutcome freezeRootForm(String runId, String userId) {
        if (formExperimentCoordinator == null) {
            // 直接构造本类的测试未注入协调器：按旧形态处理，不写冻结记录。
            world.willfrog.agent.platform.form.FormExperimentRecord record =
                    new world.willfrog.agent.platform.form.FormExperimentRecord();
            record.sourceKind = world.willfrog.agent.platform.form.FormExperimentRecord.SOURCE_HOT_DEFAULT;
            record.usageStatus = world.willfrog.agent.platform.form.FormExperimentRecord.USAGE_SKIPPED;
            record.skippedReason = FormExperimentCoordinator.SKIPPED_NO_EXPERIMENT;
            return new FreezeOutcome(record, null, null, null, List.of());
        }
        return formExperimentCoordinator.freezeForm(runId, userId);
    }

    private void confirmFormExperimentOrThrow(String runId, String userId, Map<String, Object> ext,
                                              FreezeOutcome outcome) {
        if (formExperimentCoordinator == null) {
            return;
        }
        Object bindingNode = ext.get(ExperimentRunBindingStore.CONTEXT_FIELD);
        String bindingJson = bindingNode == null ? null : writeJson(bindingNode);
        boolean confirmed = formExperimentCoordinator.confirmFormExperiment(runId, userId, bindingJson, outcome);
        if (!confirmed) {
            throw new IllegalStateException("形态冻结记录写入失败，创建未完成: runId=" + runId);
        }
    }

    private void appendPendingEvents(String runId, String userId, FreezeOutcome outcome) {
        if (outcome == null || outcome.pendingEvents() == null) {
            return;
        }
        for (PendingRunEvent pending : outcome.pendingEvents()) {
            if (pending == null) {
                continue;
            }
            appendOnce(runId, userId, pending.eventType(), pending.dedupeKey(), pending.payload());
        }
    }

    /**
     * 创建失败收尾：三段各自 try/catch、互不阻断，最后抛出原始异常。
     *
     * <p>第 1 段关闭未受理运行（步骤 7 失败且关闭调用未抛错时追加 EXPERIMENT_PREPARATION_FAILED）；
     * 第 2 段补投待追加事件（幂等去重）；第 3 段同步尝试一次使用上报。</p>
     */
    private void cleanupFailedCreate(String runId, String userId, RuntimeException failure,
                                     FreezeOutcome freezeOutcome, RuntimeException preparationFailure) {
        // 步骤 4 直接抛业务异常时，异常对象上挂着的 FreezeOutcome 既用于同步上报，也用于补投其 pendingEvents。
        FreezeOutcome effectiveOutcome = freezeOutcome;
        if (effectiveOutcome == null && failure instanceof FormExperimentException formFailure
                && formFailure.hasReportableOutcome()) {
            effectiveOutcome = formFailure.freezeOutcome();
        }
        // 第 1 段：关闭未受理运行
        try {
            String reason = createFailureCloseReason(failure, preparationFailure);
            boolean closed = closeUnacceptedCreate(runId, userId, reason);
            if (!closed) {
                log.info("创建失败收尾关闭未受理运行返回 false（已被并发关闭或已受理）: runId={}", runId);
            }
            if (preparationFailure != null) {
                var blocked = ModelSendBlocks.find(preparationFailure);
                if (blocked.isPresent()) {
                    appendOnce(runId, userId, "EXPERIMENT_PREPARATION_FAILED",
                            "form-create:" + runId + ":EXPERIMENT_PREPARATION_FAILED",
                            ModelSendBlocks.failureMetadata(blocked.get()));
                }
            }
        } catch (RuntimeException closeFailure) {
            log.error("创建失败收尾关闭未受理运行异常: runId={}", runId, closeFailure);
            addSuppressedQuietly(failure, closeFailure);
        }
        // 第 2 段：待追加事件（已落库的由去重键跳过）
        try {
            appendPendingEvents(runId, userId, effectiveOutcome);
        } catch (RuntimeException appendFailure) {
            log.error("创建失败收尾补投形态事件异常: runId={}", runId, appendFailure);
            addSuppressedQuietly(failure, appendFailure);
        }
        // 第 3 段：同步尝试一次使用上报
        try {
            reportUsageAfterCreateFailure(runId, userId, effectiveOutcome);
        } catch (RuntimeException reportFailure) {
            log.error("创建失败收尾同步使用上报异常: runId={}", runId, reportFailure);
            addSuppressedQuietly(failure, reportFailure);
        }
    }

    private void reportUsageAfterCreateFailure(String runId, String userId, FreezeOutcome effectiveOutcome) {
        if (formExperimentUsageReporter == null) {
            return;
        }
        if (extHasFormExperiment(runId, userId)) {
            formExperimentUsageReporter.reportRootSync(runId);
            return;
        }
        if (effectiveOutcome != null) {
            formExperimentUsageReporter.reportRootSync(runId, effectiveOutcome);
        }
    }

    private boolean extHasFormExperiment(String runId, String userId) {
        AgentRun fresh = runMapper.findByIdAndUser(runId, userId);
        if (fresh == null || fresh.getExt() == null || fresh.getExt().isBlank()) {
            return false;
        }
        try {
            JsonNode node = RootFormLock.parseExtNode(objectMapper, fresh.getExt());
            return RootFormLock.hasFormExperiment(node);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static String createFailureCloseReason(RuntimeException failure, RuntimeException preparationFailure) {
        // 步骤 7 非阻塞失败沿用基线固定原因 PROMPT_UNREADABLE，避免 last_error、事件与幂等读回文案漂移。
        if (preparationFailure != null) {
            return ModelSendBlocks.find(preparationFailure)
                    .map(value -> value.code())
                    .orElse("PROMPT_UNREADABLE");
        }
        var blocked = ModelSendBlocks.find(failure);
        if (blocked.isPresent()) {
            return blocked.get().code();
        }
        String message = failure == null ? null : failure.getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        return failure == null ? "unknown" : failure.getClass().getSimpleName();
    }

    private static void addSuppressedQuietly(Throwable primary, Throwable suppressed) {
        if (primary == null || suppressed == null || primary == suppressed) {
            return;
        }
        try {
            primary.addSuppressed(suppressed);
        } catch (RuntimeException ignored) {
            // 某些异常禁止附加 suppressed，忽略即可。
        }
    }

    /**
     * Create one child Run from a durable spawn intent. The caller owns the transaction that
     * also marks the intent accepted; neither side may commit without the other.
     */
    public AgentRun createChildRun(AgentRun parent,
                                   String childRunId,
                                   String rootRunId,
                                   String goal,
                                   String context,
                                   String modelName,
                                   String endpointName,
                                   int maxSteps,
                                   ChildRunMemberIdentity bindingIdentity) {
        return createChildRun(parent, childRunId, rootRunId, goal, context, modelName, endpointName,
                maxSteps, bindingIdentity, null, null, null);
    }

    /**
     * 子运行内联改造：创建子 Run 的调用方必须已经开好事务。分段字段为空时保持旧调用口径；
     * 非空时把父分段序号、模型回合与工具调用序号写进子 Run 的 ext。
     *
     * <p>内联创建时事务由桥在创建调用当场开一个短事务；它不是父分段的事务，因为执行模型的
     * 那一段本来就不在数据库事务里。子运行、协调行与服务租约在这个短事务里一起提交。</p>
     */
    public AgentRun createChildRun(AgentRun parent,
                                   String childRunId,
                                   String rootRunId,
                                   String goal,
                                   String context,
                                   String modelName,
                                   String endpointName,
                                   int maxSteps,
                                   ChildRunMemberIdentity bindingIdentity,
                                   Integer segmentSequence,
                                   Integer modelTurn,
                                   Integer memberSeq) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Child Run creation requires an active transaction");
        }
        if (parent == null || parent.getId() == null || childRunId == null || childRunId.isBlank()
                || rootRunId == null || rootRunId.isBlank() || goal == null || goal.isBlank()
                || bindingIdentity == null) {
            throw new IllegalArgumentException("Child Run creation requires parent, child, root and goal");
        }
        if (!SchedulerVersion.DUAL_POOL_V2.name().equals(parent.getSchedulerVersion())) {
            throw new IllegalArgumentException("Only dual-pool V2 Run can create a child Run");
        }
        if (childRunId.equals(parent.getId()) || childRunId.equals(rootRunId)
                || maxSteps <= 0 || maxSteps > 12) {
            throw new IllegalArgumentException("Invalid child Run identity or step limit");
        }

        ObjectNode ext = requireObjectJson(parent.getExt(), "parent ext").deepCopy();
        if (ext.path("child_run").asBoolean(false)) {
            throw new IllegalArgumentException("A child Run cannot create another child Run");
        }
        ObjectNode childContext = sanitizeChildContext(ext.path("context_json"), bindingIdentity);
        if (context != null && !context.isBlank()) {
            childContext.put("sub_agent_context", context);
        }
        String childGoal = context == null || context.isBlank()
                ? goal : goal + "\n\nContext:\n" + context;
        ext.put("user_goal", childGoal);
        ext.put("context_json", childContext.toString());
        ext.put("idempotency_key", "");
        ext.put("execution_mode", PlanExecutionMode.AUTO.name());
        ext.put("child_run", true);
        ext.put("parent_run_id", parent.getId());
        ext.put("root_run_id", rootRunId);
        ext.put("sub_agent_depth", 1);
        if (segmentSequence != null) {
            ext.put("segment_sequence", segmentSequence);
        }
        if (modelTurn != null) {
            ext.put("model_turn", modelTurn);
        }
        if (memberSeq != null) {
            ext.put("member_seq", memberSeq);
            ext.put("tool_name", "spawnSubAgent");
        }
        ext.remove("acceptanceFixtureId");
        ext.remove("acceptanceControlId");
        ext.remove(ChildRunControlBinding.CONTEXT_FIELD);
        ext.remove("acceptance_fixture_id");
        ext.remove("acceptance_control_id");
        ext.remove("debug_observability");
        Iterator<String> restoreFieldNames = ext.fieldNames();
        List<String> restoreKeys = new ArrayList<>();
        while (restoreFieldNames.hasNext()) {
            String name = restoreFieldNames.next();
            if (name.startsWith("workspace_restore_")) {
                restoreKeys.add(name);
            }
        }
        for (String restoreKey : restoreKeys) {
            ext.remove(restoreKey);
        }
        if (modelName != null && !modelName.isBlank()) {
            ext.put("model_name", modelName);
        }
        if (endpointName != null && !endpointName.isBlank()) {
            ext.put("endpoint_name", endpointName);
        }

        AgentRun child = new AgentRun();
        child.setId(childRunId);
        child.setUserId(parent.getUserId());
        child.setDeploymentId(parent.getDeploymentId());
        child.setDeploymentGenerationId(parent.getDeploymentGenerationId());
        child.setLaneTag(parent.getLaneTag());
        child.setSchedulerVersion(parent.getSchedulerVersion());
        child.setPlanGeneration(-1);
        child.setRunControlVersion(0L);
        child.setStatus(AgentRunStatus.RECEIVED);
        child.setCurrentStep(0);
        child.setMaxSteps(maxSteps);
        child.setPlanJson("{}");
        child.setSnapshotJson("{}");
        child.setLastError(null);
        child.setTtlExpiresAt(nextTtlExpiresAt());
        child.setExt(ext.toString());
        child.setExecutionCheckpointJson("{}");
        child.setRestartAttempt(0);
        child.setIdempotencyKey(null);
        child.setRequestDigest(null);

        runMapper.insert(child);
        if (!coordinationStore.ensure(childRunId)) {
            throw new IllegalStateException("Child Run did not receive a coordination row: " + childRunId);
        }
        if (leaseStore.acquire(childRunId, instanceIdentity.value(), serviceLeaseTtl()).isEmpty()) {
            throw new IllegalStateException(
                    "创建子 Run 时没有拿到服务所有权，整次创建回滚：runId=" + childRunId);
        }
        persistNewEvent(parent.getUserId(), childRunId, "RUN_RECEIVED", ext);
        messageService.createInitialMessage(childRunId, childGoal);
        return child;
    }

    private ObjectNode requireObjectJson(String value, String label) {
        try {
            JsonNode node = objectMapper.readTree(value);
            if (node instanceof ObjectNode object) {
                return object;
            }
        } catch (Exception ignored) {
            // The frozen parent contract is invalid; refuse to create a child with guessed settings.
        }
        throw new IllegalStateException(label + " must be a JSON object");
    }

    private ObjectNode sanitizeChildContext(JsonNode raw,
                                            ChildRunMemberIdentity bindingIdentity) {
        ObjectNode context;
        if (raw.isTextual()) {
            String text = raw.asText();
            if (text.isBlank()) {
                context = objectMapper.createObjectNode();
            } else {
                try {
                    context = requireObjectJson(text, "parent context");
                } catch (IllegalStateException invalidJson) {
                    context = objectMapper.createObjectNode();
                    context.put("parent_context_text", text);
                }
            }
        } else if (raw instanceof ObjectNode object) {
            context = object.deepCopy();
        } else if (raw.isMissingNode() || raw.isNull()) {
            context = objectMapper.createObjectNode();
        } else {
            throw new IllegalStateException("parent context must be a JSON object");
        }
        String childControlId = childRunControlBinding.controlIdFor(context, bindingIdentity).orElse(null);
        context.remove("acceptanceFixtureId");
        context.remove("acceptanceControlId");
        context.remove(ChildRunControlBinding.CONTEXT_FIELD);
        context.remove("acceptance_fixture_id");
        context.remove("acceptance_control_id");
        context.remove("executionMode");
        context.remove("execution_mode");
        if (childControlId != null) {
            context.put("acceptanceControlId", childControlId);
        }
        return context;
    }

    /**
     * 读回一条已经存在的 Run 时，把它的接收事实补投一次。
     *
     * <p>投射挪到提交之后，就有「库里有、事件流里没有」的可能。同键重试正是最可能碰上这种情况的
     * 请求：它当时就在场，而且上一次多半刚失败过。走的是补投那条写入（缺了才补、已有不动、
     * 也不续期），不是普通投射——普通写入会把整条 Run 的事件重新设成完整保留期，用户反复用同一个
     * 请求键重试就能让这条事件流一直不过期。补投只写持久事件流，不重发实时事件；失败不影响返回，
     * 周期修补还会再试。</p>
     */
    private AgentRun reprojectReceivedFact(AgentRun run) {
        try {
            AgentRunEvent received = eventMapper.findFirstByRunIdAndType(run.getId(), "RUN_RECEIVED");
            if (received != null) {
                eventRedisStore.repairMissing(received);
            }
        } catch (Exception e) {
            log.warn("读回 Run 时补投接收事实失败，周期修补会再试: runId={}, error={}",
                    run.getId(), e.getMessage());
        }
        return run;
    }

    /** 根记录先提交，后续远端准备及选择保存使用独立事务。 */
    private TransactionTemplate rootCreationTransactionTemplate() {
        TransactionTemplate template = transactionTemplate();
        template.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    /** 事务模板按需构造：它只是配置的载体，每次调用新建一个比放进字段更省心。 */
    private TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(transactionManager);
    }

    /** 领取服务所有权时的有效期：配置小于 1 秒时按 1 秒用。 */
    private Duration serviceLeaseTtl() {
        return Duration.ofSeconds(Math.max(1L, serviceLeaseTtlSeconds));
    }

    /** 空串与纯空白都按「没有带幂等键」处理：历史客户端会把空串传进来。 */
    private static String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        return idempotencyKey.strip();
    }

    /**
     * 读回的 Run 必须与这次请求内容一致。
     *
     * <p>摘要不一致说明同一个键被拿去提交了另一份内容：既不读回（内容不一样），也不新建（同一键两条 Run
     * 会让重复提交失去意义），直接按业务错误拒绝。</p>
     */
    private AgentRun requireSameRequestDigest(AgentRun existing, String requestDigest, String userId) {
        if (existing.getRequestDigest() == null
                || !existing.getRequestDigest().equals(requestDigest)) {
            throw new RunIdempotencyConflictException(
                    "同一个幂等键已经对应另一份创建请求：userId=" + userId + ", runId=" + existing.getId());
        }
        return existing;
    }

    private static String normalizeLaneTag(String laneTag) {
        return DeploymentIdentity.normalizeLaneTag(laneTag);
    }

    /**
     * 判断当前 run 是否还可继续执行。
     *
     * <p>不可执行的条件:</p>
     * <ul>
     *   <li>run 不存在</li>
     *   <li>状态为 CANCELED / EXPIRED / WAITING</li>
     *   <li>TTL 已过期</li>
     * </ul>
     *
     * <p>调用方一般是 AgentRunExecutor 在进入执行前做最后一次检查,
     * 避免对一个已经被用户取消的 run 继续浪费 LLM 资源。</p>
     *
     * @param runId  任务 ID
     * @param userId 用户 ID
     * @return 可执行返回 true，否则返回 false
     */
    public boolean isRunnable(String runId, String userId) {
        AgentRun run = runMapper.findByIdAndUser(runId, userId);
        if (run == null) {
            return false;
        }
        if (run.getStatus() == AgentRunStatus.CANCELED) {
            log.info("Run canceled, stop: {}", runId);
            return false;
        }
        if (run.getStatus() == AgentRunStatus.EXPIRED) {
            log.info("Run expired, stop: {}", runId);
            return false;
        }
        if (run.getStatus() == AgentRunStatus.WAITING) {
            log.info("Run paused (waiting), stop: {}", runId);
            return false;
        }
        if (run.getStatus() == AgentRunStatus.WAITING_TOOL_JOB) {
            // 这是长工具主动让出 Agent worker 的持久状态。旧 pipeline 必须在所有后续入口停下；
            // 工具完成后的继续执行由 token/version 保护的 resume launcher 重新排队，不能在此原地恢复。
            log.info("Run suspended for external tool job, stop: {}", runId);
            return false;
        }
        if (run.getTtlExpiresAt() != null && OffsetDateTime.now().isAfter(run.getTtlExpiresAt())) {
            log.info("Run expired (ttl), stop: {}", runId);
            return false;
        }
        return true;
    }

    /**
     * 追加事件到 run 的事件流中。
     *
     * <p>事件 seq 通过 {@link #nextSeq} 借助 Redis INCR 原子生成,即便多线程并发追加
     * 也能保证事件顺序唯一。落库失败时直接抛 {@link IllegalStateException} fail-fast,
     * 避免静默丢事件导致数据流缺失。</p>
     *
     * <p>顺序是先落库、再把这份事实投射到 Redis 与实时频道。反过来先投 Redis 的话，落库失败时
     * 回滚不掉已经发出去的那条，读者会看到一条不存在的 Run 的事件；数据库这一行才是权威，
     * 投射失败可以从它重建。</p>
     *
     * @param runId     任务 ID
     * @param userId    用户 ID
     * @param eventType 事件类型
     * @param payload   事件负载（对象会序列化为 JSON）
     */
    public void append(String runId, String userId, String eventType, Object payload) {
        AgentRun run = runMapper.findByIdAndUser(runId, userId);
        if (run == null) {
            return;
        }
        boolean callerHasTx = TransactionSynchronizationManager.isActualTransactionActive();
        persistAppendWithSeqRetry(userId, runId, eventType, payload, callerHasTx, true);
    }

    /**
     * 创建根运行和子运行时使用：序号在持久化 Bean 外预留，投影由持久化 Bean 在提交后注册。
     */
    private AgentRunEvent persistNewEvent(String userId, String runId, String eventType, Object payload) {
        int seq = nextSeq(runId);
        return persistService.persistAppend(userId, runId, eventType, toPayloadJson(payload), seq,
                this::projectAppended);
    }

    /**
     * 事件序号用 Redis 原子递增。插入仍然撞上现有事件表 {@code (run_id, seq)} 时，
     * 仅当调用方原本没有事务、且约束名精确为 {@code alphafrog_agent_run_event_run_id_seq_key}
     * 时，按库里的最大序号重铺一次并再写一行。归档表唯一约束不进入序号重试。
     */
    private AgentRunEvent persistAppendWithSeqRetry(String userId, String runId, String eventType,
                                                    Object payload, boolean callerHasTx, boolean allowSeqRetry) {
        int nextSeq = nextSeq(runId);
        try {
            return persistService.persistAppend(userId, runId, eventType, toPayloadJson(payload), nextSeq,
                    this::projectAppended);
        } catch (RuntimeException failure) {
            if (allowSeqRetry
                    && !callerHasTx
                    && isRunSeqConflict(failure)) {
                reseedEventSeqFromDatabase(runId);
                return persistAppendWithSeqRetry(userId, runId, eventType, payload, callerHasTx, false);
            }
            String msg = String.format(
                    "Append event failed (fail-fast): runId=%s, eventType=%s, seq=%d",
                    runId, eventType, nextSeq
            );
            log.error(msg, failure);
            throw new IllegalStateException(msg, failure);
        }
    }

    private String toPayloadJson(Object payload) {
        return payload instanceof String ? (String) payload : writeJson(payload);
    }

    /**
     * 把已经落库的事件投射到 Redis 与实时频道。
     *
     * <p>投射失败不抛错：数据库那一行已经是权威，事件流可以由它重建（{@link #appendOnce} 的重复调用
     * 就是按已落库的行补齐 Redis 的那条路），这里把失败记清楚就够，不能让已经提交的事实变成一次失败。</p>
     */
    private void projectAppended(AgentRunEvent event) {
        try {
            eventRedisStore.append(event);
            // Terminal events flush the pending buffer immediately so no events are lost.
            if (isTerminalEventType(event.getEventType())) {
                eventRedisStore.flush(event.getRunId());
            }
            publishLiveEvent(event.getRunId(), event.getSeq(), event.getEventType(),
                    event.getPayloadJson(), event.getCreatedAt());
        } catch (Exception e) {
            log.warn("事件已落库但投射失败（可由已落库的行重建）: runId={}, eventType={}, seq={}, error={}",
                    event.getRunId(), event.getEventType(), event.getSeq(), e.getMessage());
        }
    }

    /**
     * Appends one logical event exactly once. PostgreSQL is the idempotency authority;
     * a duplicate call heals the Redis event stream from the already persisted row
     * without republishing the live event.
     *
     * @return {@code true} when this call inserted the logical event, {@code false}
     *         when an earlier call already persisted the same dedupe key
     */
    public boolean appendOnce(String runId,
                              String userId,
                              String eventType,
                              String dedupeKey,
                              Object payload) {
        if (dedupeKey == null || dedupeKey.isBlank()) {
            throw new IllegalArgumentException("dedupeKey is required");
        }
        AgentRun run = runMapper.findByIdAndUser(runId, userId);
        if (run == null) {
            return false;
        }
        boolean callerHasTx = TransactionSynchronizationManager.isActualTransactionActive();
        String trimmedKey = dedupeKey.trim();
        int seq = nextSeq(runId);
        AgentRunEventPersistService.PersistOnceOutcome outcome = persistService.persistAppendOnce(
                userId, runId, eventType, toPayloadJson(payload), seq, trimmedKey,
                this::projectAppendOnceNewRow);
        if (!outcome.inserted()) {
            AgentRunEvent existing = outcome.event();
            if (existing == null) {
                throw new IllegalStateException("Dedupe conflict without persisted event: runId=" + runId
                        + ", dedupeKey=" + trimmedKey);
            }
            if (callerHasTx) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            eventRedisStore.repairMissing(existing);
                        } catch (Exception e) {
                            log.warn("逻辑重复事件补投 Redis 失败: runId={}, seq={}, error={}",
                                    existing.getRunId(), existing.getSeq(), e.getMessage());
                        }
                    }
                });
            } else {
                eventRedisStore.repairMissing(existing);
            }
            return false;
        }
        if (!callerHasTx && outcome.redisAppendOrFlushFailure() != null) {
            throw new IllegalStateException(
                    "appendOnce 已提交但 Redis 投影失败: runId=" + runId + ", seq=" + seq,
                    outcome.redisAppendOrFlushFailure());
        }
        return true;
    }

    /**
     * {@code appendOnce} 新行提交后的 Redis 追加、条件冲刷与实时发布。
     * {@code append} 或 {@code flush} 失败记入返回值，不逃出 {@code afterCommit}。
     */
    private Exception projectAppendOnceNewRow(AgentRunEvent event) {
        Exception redisFailure = null;
        try {
            eventRedisStore.append(event);
        } catch (Exception e) {
            redisFailure = e;
            log.warn("事件已落库但 Redis append 失败: runId={}, eventType={}, seq={}, error={}",
                    event.getRunId(), event.getEventType(), event.getSeq(), e.getMessage());
        }
        try {
            if (isTerminalEventType(event.getEventType()) || "TOOL_CALL_FINISHED".equals(event.getEventType())) {
                eventRedisStore.flush(event.getRunId());
            }
        } catch (Exception e) {
            redisFailure = e;
            log.warn("事件已落库但 Redis flush 失败: runId={}, eventType={}, seq={}, error={}",
                    event.getRunId(), event.getEventType(), event.getSeq(), e.getMessage());
        }
        publishLiveEvent(event.getRunId(), event.getSeq(), event.getEventType(),
                event.getPayloadJson(), event.getCreatedAt());
        return redisFailure;
    }

    /**
     * 按 seq 游标增量读取事件。普通查询入口读取 PostgreSQL。
     */
    public List<AgentRunEvent> listByRunIdAfterSeq(String runId, int afterSeq, int limit) {
        return listByRunIdAfterSeqFromDatabase(runId, afterSeq, limit);
    }

    /**
     * 管理员诊断读取专用：直接读取 PostgreSQL 权威事件，不探测或冲刷 Redis 投影。
     *
     * <p>普通读路径会先把进程内 pending 事件批量写入 Redis，以保证在线页面不漏事件；
     * 诊断采集承诺 GET 不产生 Redis 写入，因此必须显式使用这组数据库直读方法。</p>
     */
    public List<AgentRunEvent> listByRunIdAfterSeqFromDatabase(String runId, int afterSeq, int limit) {
        return eventMapper.listByRunIdAfterSeq(runId, afterSeq, limit);
    }

    /**
     * 按 run 与去重键读取 PostgreSQL 权威事件。
     *
     * <p>去重键是 durable 生命周期状态的主键，不能只读可能过期的 Redis 投影。
     * 子代理用它在进程内句柄丢失后重放已持久化的 accepted/terminal 状态。</p>
     */
    public Optional<AgentRunEvent> findByDedupeKey(String runId, String dedupeKey) {
        if (runId == null || runId.isBlank() || dedupeKey == null || dedupeKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(eventMapper.findByRunIdAndDedupeKey(runId, dedupeKey.trim()));
    }

    /**
     * 读取 run 最近 N 条事件。普通查询入口读取 PostgreSQL。
     */
    public List<AgentRunEvent> listLatestByRunId(String runId, int limit) {
        return listLatestByRunIdFromDatabase(runId, limit);
    }

    /** 管理员诊断读取专用：直接读取 PostgreSQL 最近事件，不冲刷 Redis pending。 */
    public List<AgentRunEvent> listLatestByRunIdFromDatabase(String runId, int limit) {
        return eventMapper.listLatestByRunId(runId, limit);
    }

    /**
     * 读取 run 全部事件。普通查询入口读取 PostgreSQL。
     */
    public List<AgentRunEvent> listByRunId(String runId) {
        return listByRunIdFromDatabase(runId);
    }

    /** 管理员诊断读取专用：直接读取 PostgreSQL 全量事件，不冲刷 Redis pending。 */
    public List<AgentRunEvent> listByRunIdFromDatabase(String runId) {
        return eventMapper.listByRunId(runId);
    }

    public AgentRunEvent findLatestByRunId(String runId) {
        return findLatestByRunIdFromDatabase(runId);
    }

    /** 管理员诊断读取专用：直接读取 PostgreSQL 最后一条事件，不冲刷 Redis pending。 */
    public AgentRunEvent findLatestByRunIdFromDatabase(String runId) {
        return eventMapper.findLatestByRunId(runId);
    }

    public Integer findMaxSeq(String runId) {
        return findMaxSeqFromDatabase(runId);
    }

    /** 管理员诊断读取专用：直接读取 PostgreSQL 最大事件序号，不冲刷 Redis pending。 */
    public Integer findMaxSeqFromDatabase(String runId) {
        return eventMapper.findMaxSeq(runId);
    }

    /**
     * 组装 run 级 Redis live 事件频道。
     *
     * @param runId 任务 ID
     * @return Redis channel，例如 {@code agent:events:<runId>}
     */
    public static String eventChannel(String runId) {
        return EVENT_CHANNEL_PREFIX + (runId == null ? "" : runId);
    }

    /** 最终回答实时推流抢占键：按运行编号命名，值为持有者令牌，带短有效期。 */
    public static String answerStreamClaimKey(String runId) {
        return ANSWER_STREAM_CLAIM_KEY_PREFIX + (runId == null ? "" : runId);
    }

    /**
     * 在打开最终回答实时推流开关之前抢占一次推流资格。
     *
     * <p>使用 Redis 的“不存在才写入”原子操作。抢占成功返回本次持有令牌；已经有另一个
     * worker 在推流、或 Redis 调用失败时返回 null，本次运行只生成最终回答并通过结果接口返回，
     * 不推送实时正文，避免租约丢失重跑时两条流交错。</p>
     */
    public String tryClaimAnswerStream(String runId) {
        if (runId == null || runId.isBlank()) {
            return null;
        }
        try {
            String token = UUID.randomUUID().toString();
            Boolean claimed = redisTemplate.opsForValue().setIfAbsent(
                    answerStreamClaimKey(runId), token, ANSWER_STREAM_CLAIM_TTL);
            return Boolean.TRUE.equals(claimed) ? token : null;
        } catch (RuntimeException e) {
            log.warn("[AgentRunEventService] answer stream claim failed, skip live stream: runId={}, error={}",
                    runId, e.getMessage());
            return null;
        }
    }

    /** 最终回答结束时释放本次持有的推流抢占键；只删除值仍等于自己令牌的键。 */
    public void releaseAnswerStreamClaim(String runId, String token) {
        if (runId == null || runId.isBlank() || token == null || token.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_ANSWER_STREAM_CLAIM_SCRIPT,
                    List.of(answerStreamClaimKey(runId)), token);
        } catch (RuntimeException e) {
            log.warn("[AgentRunEventService] answer stream claim release failed: runId={}, error={}",
                    runId, e.getMessage());
        }
    }

    /**
     * 续期当前持有的推流抢占键。用 Lua 比对持有值后再延长有效期；
     * 键已消失或值已被其他 worker 替换时返回 false，表示续期应停止。
     */
    public boolean renewAnswerStreamClaim(String runId, String token) {
        if (runId == null || runId.isBlank() || token == null || token.isBlank()) {
            return false;
        }
        Long renewed = redisTemplate.execute(RENEW_ANSWER_STREAM_CLAIM_SCRIPT,
                List.of(answerStreamClaimKey(runId)), token,
                String.valueOf(ANSWER_STREAM_CLAIM_TTL.toMillis()));
        return renewed != null && renewed > 0;
    }

    /**
     * 在最终回答持有推流键期间定期续期，避免长回答或慢模型超过初始有效期后键先过期。
     * 续期只在持有期间每 60 秒调用一次 Redis，不随每帧正文触发；返回的句柄用于在结束时停止续期。
     */
    public AutoCloseable startAnswerStreamClaimRenewal(String runId, String token) {
        return startAnswerStreamClaimRenewal(runId, token, ANSWER_STREAM_CLAIM_RENEWER,
                ANSWER_STREAM_CLAIM_RENEW_INTERVAL.toMillis());
    }

    AutoCloseable startAnswerStreamClaimRenewal(String runId,
                                                String token,
                                                ScheduledExecutorService scheduler,
                                                long intervalMillis) {
        if (runId == null || runId.isBlank() || token == null || token.isBlank()) {
            return () -> { };
        }
        try {
            ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
                try {
                    if (!renewAnswerStreamClaim(runId, token)) {
                        log.info("[AgentRunEventService] answer stream claim lost or expired, stop renewal: runId={}",
                                runId);
                        throw new CancellationException("answer stream claim lost");
                    }
                } catch (CancellationException e) {
                    throw e;
                } catch (RuntimeException e) {
                    log.warn("[AgentRunEventService] answer stream claim renew failed, will retry: runId={}, error={}",
                            runId, e.getMessage());
                }
            }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        } catch (RuntimeException e) {
            log.warn("[AgentRunEventService] answer stream claim renewal schedule failed: runId={}, error={}",
                    runId, e.getMessage());
            return () -> { };
        }
    }

    /**
     * Terminal event types that trigger immediate buffer flush.
     * These indicate the run has reached a final state and no more
     * events are expected; flushing ensures nothing is left buffered.
     */
    private static boolean isTerminalEventType(String eventType) {
        if (eventType == null) {
            return false;
        }
        return switch (eventType) {
            case "WORKFLOW_COMPLETED",
                 "MESSAGE_COMPLETED",
                 "WORKFLOW_FAILED",
                 "CANCELED",
                 "RUN_EXPIRED",
                 "DAG_EXECUTION_COMPLETED",
                 "SUB_AGENT_TERMINAL" -> true;
            default -> false;
        };
    }

    /**
     * 只经 Redis 内存实时通道广播一条事件，不写 PostgreSQL、不占用持久化事件序号。
     *
     * <p>事件序号固定为 0，经网关映射后自动带 {@code durable=false} 与 {@code id=null}，
     * 不会出现在 {@code /events} 回放中，也不会推进 {@code lastSeq}。</p>
     *
     * @param runId     任务 ID
     * @param eventType 事件类型，例如 {@code ANSWER_DELTA}
     * @param payload   事件载荷（Map 或已序列化的 JSON 字符串）
     */
    public void publishLiveOnly(String runId, String eventType, Object payload) {
        if (runId == null || runId.isBlank() || eventType == null || eventType.isBlank()) {
            return;
        }
        String payloadJson = payload instanceof String ? (String) payload : writeJson(payload);
        publishLiveEvent(runId, 0, eventType, payloadJson, OffsetDateTime.now());
    }

    private void publishLiveEvent(String runId,
                                  int seq,
                                  String eventType,
                                  String payloadJson,
                                  OffsetDateTime createdAt) {
        try {
            AgentRunEventEnvelope envelope = new AgentRunEventEnvelope(
                    runId,
                    seq,
                    eventType,
                    payloadJson == null || payloadJson.isBlank() ? "{}" : payloadJson,
                    (createdAt == null ? OffsetDateTime.now() : createdAt).toInstant().toString()
            );
            redisTemplate.convertAndSend(eventChannel(runId), writeJson(envelope));
        } catch (Exception e) {
            log.warn("[AgentRunEventService] live event publish failed: runId={}, eventType={}, seq={}, error={}",
                    runId, eventType, seq, e.getMessage());
        }
    }

    /**
     * 从 ext JSON 中提取用户目标。
     *
     * <p>返回的是落库的 {@code user_goal} 原文，例如用户提交的中文策略。规划器和执行器
     * 看到的目标由 {@link #assembleModelVisibleGoal(String, String)} 另拼，不经过本方法写回。</p>
     *
     * @param extJson ext 字段 JSON
     * @return user_goal 字段值
     */
    public String extractUserGoal(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return "";
        }
        try {
            Map<?, ?> map = objectMapper.readValue(extJson, Map.class);
            Object v = map.get("user_goal");
            return v == null ? "" : String.valueOf(v);
        } catch (Exception e) {
            return "";
        }
    }

    /** 已拼进模型可见目标的期初表单段落标记，避免规划与执行各拼一次时重复追加。 */
    static final String BACKTEST_INITIAL_GOAL_MARKER = "【期初表单参数";

    /**
     * 拼给规划器和执行器看的用户目标：在用户原文后面追加规则分仓回测的期初表单参数。
     *
     * <p>只读 {@code ext.backtest_initial_dataset}，不改 {@code ext.user_goal}，也不写
     * 规则分仓扩展字段里的 {@code lastInput.message}。刷新表单时仍应还原用户原来的中文策略。</p>
     *
     * @param userGoal 当前用户目标原文（创建时的策略，或追问消息正文）
     * @param extJson  运行扩展字段 JSON
     * @return 模型可见目标；非回测或缺少期初数据集时原样返回
     */
    public String assembleModelVisibleGoal(String userGoal, String extJson) {
        String goal = userGoal == null ? "" : userGoal;
        if (goal.contains(BACKTEST_INITIAL_GOAL_MARKER)) {
            return goal;
        }
        String formatted = formatBacktestInitialDatasetForGoal(extJson);
        if (formatted.isEmpty()) {
            return goal;
        }
        if (goal.isBlank()) {
            return formatted;
        }
        return goal + "\n\n" + formatted;
    }

    private String formatBacktestInitialDatasetForGoal(String extJson) {
        if (!BacktestSceneSupport.isPortfolioRuleBacktest(extJson, objectMapper)) {
            return "";
        }
        JsonNode body = readBacktestInitialDatasetBody(extJson);
        if (body == null || !body.isObject()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        text.append("【期初表单参数（只读，已挂载为运行级数据集编号 1：")
                .append(BacktestSceneSupport.INITIAL_STATE_FILE)
                .append("）】\n");
        text.append("回测开始日：").append(textValue(body.get("startDate"))).append('\n');
        text.append("回测结束日：").append(textValue(body.get("endDate"))).append('\n');
        text.append("成交价口径：").append(formatPriceMode(textValue(body.get("priceMode")))).append('\n');
        text.append("佣金费率：").append(decimalText(body.get("commissionRate"))).append('\n');
        text.append("期初现金：").append(textValue(body.get("cash"))).append('\n');
        text.append("上市持仓：").append(formatListedHoldings(body.get("listedPositions"))).append('\n');
        text.append("场外持仓：").append(formatOtcHoldings(body.get("otcPositions"))).append('\n');
        text.append("现金流：").append(formatCashFlows(body.get("cashFlows")));
        return text.toString();
    }

    private JsonNode readBacktestInitialDatasetBody(String extJson) {
        JsonNode ext = BacktestSceneSupport.parseObject(extJson, objectMapper);
        if (ext == null) {
            return null;
        }
        JsonNode dataset = ext.get(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY);
        if (dataset == null || dataset.isNull() || !dataset.isObject()) {
            return null;
        }
        JsonNode normalized = dataset.get("normalized");
        if (normalized != null && normalized.isObject()) {
            return normalized;
        }
        JsonNode content = dataset.get("content");
        if (content == null || content.isNull()) {
            return null;
        }
        if (content.isObject()) {
            return content;
        }
        if (content.isTextual()) {
            return BacktestSceneSupport.parseObject(content.asText(), objectMapper);
        }
        return null;
    }

    private static String formatPriceMode(String mode) {
        if ("hl_avg".equals(mode)) {
            return "hl_avg（当日最高价与最低价的平均价）";
        }
        return mode;
    }

    private static String formatListedHoldings(JsonNode listed) {
        if (listed == null || !listed.isArray() || listed.size() == 0) {
            return "无";
        }
        List<String> parts = new ArrayList<>();
        for (JsonNode item : listed) {
            if (item == null || !item.isObject()) {
                continue;
            }
            String tsCode = textValue(item.get("tsCode"));
            String qty = textValue(item.get("qty"));
            if (tsCode.isEmpty() && qty.isEmpty()) {
                continue;
            }
            parts.add(tsCode + " " + qty + " 股");
        }
        return parts.isEmpty() ? "无" : String.join("；", parts);
    }

    private static String formatOtcHoldings(JsonNode otc) {
        if (otc == null || !otc.isArray() || otc.size() == 0) {
            return "无";
        }
        List<String> parts = new ArrayList<>();
        for (JsonNode item : otc) {
            if (item == null || !item.isObject()) {
                continue;
            }
            String tsCode = textValue(item.get("tsCode"));
            String qty = textValue(item.get("qty"));
            if (tsCode.isEmpty() && qty.isEmpty()) {
                continue;
            }
            parts.add(tsCode + " " + qty + " 份");
        }
        return parts.isEmpty() ? "无" : String.join("；", parts);
    }

    private static String formatCashFlows(JsonNode flows) {
        if (flows == null || !flows.isArray() || flows.size() == 0) {
            return "无";
        }
        List<String> parts = new ArrayList<>();
        for (JsonNode item : flows) {
            if (item == null || !item.isObject()) {
                continue;
            }
            String date = textValue(item.get("date"));
            String amount = textValue(item.get("amount"));
            String note = textValue(item.get("note"));
            StringBuilder part = new StringBuilder();
            part.append(date).append(" 金额 ").append(amount);
            if (!note.isEmpty()) {
                part.append("（").append(note).append("）");
            }
            parts.add(part.toString());
        }
        return parts.isEmpty() ? "无" : String.join("；", parts);
    }

    private static String textValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (node.isNumber()) {
            return decimalText(node);
        }
        String text = node.asText();
        return text == null ? "" : text.trim();
    }

    private static String decimalText(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        try {
            return new BigDecimal(node.asText()).stripTrailingZeros().toPlainString();
        } catch (Exception ignored) {
            return node.asText();
        }
    }

    /**
     * 会话标题优先级：
     * 1) ext.title（重命名后显示名）
     * 2) ext.user_goal（历史默认标题）
     */
    public String extractRunDisplayTitle(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return "";
        }
        try {
            Map<?, ?> map = objectMapper.readValue(extJson, Map.class);
            // 优先 title:用户主动重命名时写入
            Object title = map.get("title");
            if (title != null && !String.valueOf(title).isBlank()) {
                return String.valueOf(title).trim();
            }
            // 退到 user_goal:历史默认标题
            Object userGoal = map.get("user_goal");
            return userGoal == null ? "" : String.valueOf(userGoal);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 从 ext JSON 中提取模型名。
     *
     * @param extJson ext 字段 JSON
     * @return model_name 字段值
     */
    public String extractModelName(String extJson) {
        return extractField(extJson, "model_name");
    }

    /**
     * 从 ext JSON 中提取端点名。
     *
     * @param extJson ext 字段 JSON
     * @return endpoint_name 字段值
     */
    public String extractEndpointName(String extJson) {
        return extractField(extJson, "endpoint_name");
    }

    /**
     * run 级开关：是否抓取 LLM 原始请求。
     * 支持 ext 明文字段与 context_json 回退读取。
     */
    public boolean extractCaptureLlmRequests(String extJson) {
        return extractBooleanFromExt(extJson, "capture_llm_requests", "captureLlmRequests", "capture_llm_requests")
                || extractBooleanFromExt(extJson,
                world.willfrog.agent.platform.capability.RunCapabilitySnapshot.INTERNAL_CAPTURE_LLM_REQUESTS,
                "internalCaptureLlmRequests",
                world.willfrog.agent.platform.capability.RunCapabilitySnapshot.INTERNAL_CAPTURE_LLM_REQUESTS);
    }

    /**
     * 追问时按最新角色刷新权限快照，并把提问轮次加一。新一轮单工具次数从零开始。
     *
     * <p>最终 {@code allowed_tools} 按根运行锁定的工具形态与最新角色权限求交集：技能形态使用
     * {@link FormToolPolicy#intersectAllowedTools(String, Map)}，旧形态保持角色允许工具；根运行 ext
     * 严格解析失败或查不到时抛异常失败关闭，不把全量工具写回去。</p>
     */
    public void refreshCapabilitySnapshot(String runId, String userId, Map<String, Object> capabilitySnapshot) {
        refreshCapabilitySnapshot(runId, userId, capabilitySnapshot, null);
    }

    /**
     * 带根运行编号的刷新重载：追问入口传入解析好的根运行编号；为空时从当前运行 ext 的
     * {@code root_run_id} 解析（两处口径一致）。
     */
    public void refreshCapabilitySnapshot(String runId, String userId,
                                          Map<String, Object> capabilitySnapshot,
                                          String rootRunIdHint) {
        if (runId == null || runId.isBlank() || userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("refreshCapabilitySnapshot requires runId and userId");
        }
        AgentRun run = runMapper.findByIdAndUser(runId, userId);
        if (run == null) {
            throw new IllegalArgumentException("run not found: " + runId);
        }
        Map<String, Object> writable;
        try {
            writable = new HashMap<>(world.willfrog.agent.platform.capability.RunCapabilitySnapshot
                    .parseExtStrict(run.getExt(), objectMapper));
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("当前运行权限快照解析失败，拒绝刷新: runId=" + runId, invalid);
        }
        String rootId = rootRunIdHint == null || rootRunIdHint.isBlank()
                ? world.willfrog.agent.platform.capability.RunCapabilitySnapshot.rootRunId(writable, runId)
                : rootRunIdHint.trim();
        Map<String, Object> rootExt;
        if (rootId.equals(runId)) {
            rootExt = writable;
        } else {
            AgentRun root = runMapper.findByIdAndUser(rootId, userId);
            if (root == null) {
                throw new IllegalStateException("根运行不存在，拒绝刷新权限快照: rootRunId=" + rootId);
            }
            try {
                rootExt = world.willfrog.agent.platform.capability.RunCapabilitySnapshot
                        .parseExtStrict(root.getExt(), objectMapper);
            } catch (RuntimeException invalid) {
                throw new IllegalStateException("根运行权限快照解析失败，拒绝刷新: rootRunId=" + rootId, invalid);
            }
        }
        String lockedMode;
        try {
            lockedMode = RootFormLock.lockedModeStrict(rootExt);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("根运行形态锁定结构无法识别，拒绝刷新: rootRunId=" + rootId, invalid);
        }
        int nextTurn = world.willfrog.agent.platform.capability.RunCapabilitySnapshot.turnGeneration(writable) + 1;
        boolean backtestRoot = BacktestSceneCapabilityComposer.isBacktestRunExt(
                objectMapper.valueToTree(rootExt));
        Map<String, Object> incoming = new HashMap<>();
        if (capabilitySnapshot != null) {
            incoming.putAll(capabilitySnapshot);
        }
        if (backtestRoot) {
            BacktestSceneCapabilityComposer.overlay(incoming, capabilitiesFromSnapshot(incoming));
        }
        world.willfrog.agent.platform.capability.RunCapabilitySnapshot.mergeSnapshot(writable, incoming);
        if (backtestRoot) {
            BacktestSceneCapabilityComposer.overlay(writable, capabilitiesFromSnapshot(incoming));
        } else if (FormArchitecture.MODE_SKILL_ON_DEMAND.equals(lockedMode)) {
            List<String> allowed = FormToolPolicy.intersectAllowedTools(lockedMode, capabilitySnapshot);
            writable.put("allowed_tools", allowed == null ? List.of() : allowed);
        }
        writable.put("turn_generation", nextTurn);
        if (runMapper.updateExt(runId, userId, writeJson(writable)) <= 0) {
            throw new IllegalStateException("未能刷新运行权限快照: " + runId);
        }
    }

    private static UserCapabilities capabilitiesFromSnapshot(Map<String, Object> snapshot) {
        UserCapabilities.Builder builder = UserCapabilities.builder();
        if (snapshot == null || snapshot.isEmpty()) {
            return builder.build();
        }
        Object roleKey = snapshot.get("role_key");
        if (roleKey != null && !String.valueOf(roleKey).isBlank()) {
            builder.roleKey(String.valueOf(roleKey));
        }
        Object allowed = snapshot.get("allowed_tools");
        if (allowed instanceof List<?> list) {
            builder.allowedTools(list.stream().map(String::valueOf).toList());
        }
        Object denied = snapshot.get("denied_tools");
        if (denied instanceof List<?> list) {
            builder.deniedTools(list.stream().map(String::valueOf).toList());
        }
        Object budgets = snapshot.get("tool_call_budgets");
        if (budgets instanceof Map<?, ?> map) {
            Map<String, Integer> parsed = new HashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                parsed.put(String.valueOf(entry.getKey()), toBudgetInt(entry.getValue()));
            }
            builder.toolCallBudgets(parsed);
        }
        Object defaultBudget = snapshot.get("default_tool_call_budget");
        if (defaultBudget instanceof Number number) {
            builder.defaultToolCallBudget(number.intValue());
        }
        return builder.build();
    }

    private static int toBudgetInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /**
     * run 级调试模式：
     * 开启后会把关键中间态写入微服务日志，便于线上问题复盘。
     */
    public boolean extractDebugMode(String extJson) {
        return extractBooleanFromExt(extJson, "debug_mode", "debugMode", "debug_mode");
    }

    /**
     * 从 ext JSON 中提取执行模式。
     *
     * <p>兼容 snake_case ({@code execution_mode}) 和 camelCase ({@code executionMode}) 两种命名。
     * 未配置时返回 {@code "AUTO"},由 Planner 根据 Plan 特征自动选择 LINEAR 或 DAG。
     * 非法值会明确抛出 {@link IllegalArgumentException}，不能静默回退。</p>
     *
     * @param extJson ext 字段 JSON
     * @return execution_mode 字段值，默认为 AUTO
     */
    public String extractExecutionMode(String extJson) {
        String mode = extractField(extJson, "execution_mode");
        if (mode == null || mode.isBlank()) {
            mode = extractField(extJson, "executionMode");
        }
        return parseExecutionMode(mode).name();
    }

    /**
     * 从 ext JSON 中提取强类型 requested execution mode。
     *
     * <p>这是 pipeline 的统一入口；与 {@link #extractExecutionMode(String)} 使用同一套
     * trim / 忽略大小写 / 失败即关闭规则。</p>
     */
    public PlanExecutionMode extractPlanExecutionMode(String extJson) {
        return parseExecutionMode(extractExecutionMode(extJson));
    }

    /**
     * 统一解析 execution mode。
     *
     * @param raw 原始模式；null/空白表示未指定
     * @return LINEAR、DAG 或 AUTO
     * @throws IllegalArgumentException 非法值
     */
    public static PlanExecutionMode parseExecutionMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return PlanExecutionMode.AUTO;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        try {
            return PlanExecutionMode.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("unsupported_execution_mode:" + normalized, e);
        }
    }

    /**
     * 从 ext JSON 中提取是否启用 Plan Patch（默认 false）。
     */
    public boolean extractEnablePlanPatch(String extJson) {
        return extractBooleanFromExt(extJson, "enable_plan_patch", "enablePlanPatch", "enable_plan_patch");
    }

    /**
     * 从 ext JSON 中提取每次 run 的 maxTodos 上限（可选，未传则返回 null，由服务端配置提供默认值）。
     *
     * <p>兼容两种命名,容错解析:</p>
     * <ul>
     *   <li>缺失/空白 → null(由调用方使用配置默认值)</li>
     *   <li>非数字 → null</li>
     *   <li>非正数 → null(避免出现 0 步骤这种无意义配置)</li>
     * </ul>
     */
    public Integer extractMaxTodos(String extJson) {
        String raw = extractField(extJson, "max_todos");
        if (raw == null || raw.isBlank()) {
            raw = extractField(extJson, "maxTodos");
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 从 contextJson 中提取执行模式。
     * 仅在 createRun 时使用,把 contextJson 中潜在的 execution_mode 提升到 ext 顶层。
     */
    private String extractExecutionModeFromContext(String contextJson) {
        if (contextJson == null || contextJson.isBlank()) {
            return null;
        }
        try {
            Map<?, ?> map = objectMapper.readValue(contextJson, Map.class);
            Object mode = map.get("execution_mode");
            if (mode == null || mode.toString().isBlank()) {
                mode = map.get("executionMode");
            }
            return mode != null ? mode.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 提取用户指定的 OpenRouter provider 偏好顺序。
     *
     * <p>查找顺序:ext.provider 优先,缺失时回退到 context_json.provider。
     * provider 值为逗号分隔字符串,解析后去重去空白返回列表。</p>
     *
     * @return provider 名列表,无配置时返回空列表
     */
    public List<String> extractOpenRouterProviderOrder(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return List.of();
        }
        try {
            Map<?, ?> map = objectMapper.readValue(extJson, Map.class);
            Object raw = map.get("provider");
            List<String> providers = parseProviderOrderValue(raw);
            if (!providers.isEmpty()) {
                return providers;
            }
            // ext 顶层没有就尝试 context_json 内的 provider
            Object contextRaw = map.get("context_json");
            if (!(contextRaw instanceof String contextJson) || contextJson.isBlank()) {
                return List.of();
            }
            Map<?, ?> contextMap = objectMapper.readValue(contextJson, Map.class);
            return parseProviderOrderValue(contextMap.get("provider"));
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 提取 Planner 候选方案数量。
     * 用于并行规划场景:一次 run 同时生成 N 个候选 Plan,后选择最佳。
     *
     * @return 非负整数,缺失或解析失败返回 0
     */
    public int extractPlannerCandidateCount(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return 0;
        }
        try {
            Map<?, ?> map = objectMapper.readValue(extJson, Map.class);
            Object raw = map.get("planner_candidate_count");
            if (raw == null) {
                return 0;
            }
            if (raw instanceof Number number) {
                return Math.max(0, number.intValue());
            }
            String text = String.valueOf(raw).trim();
            if (text.isBlank()) {
                return 0;
            }
            return Math.max(0, Integer.parseInt(text));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 提取 run 级 config 配置。
     * <p>
     * 默认值：
     * - webSearch.enabled = false
     * - webSearch.backend/strength/skipHotCache/skipRagPrefetch/maxResults = unset
     * - codeInterpreter.enabled = true（保持历史行为兼容）
     * - codeInterpreter.maxCredits = 0
     * - smartRetrieval.enabled = false
     *
     * <p>查找路径:优先 {@code ext.context_json.config},退到 {@code ext.config}。
     * 任一节点缺失/解析异常 → 返回 {@link RunConfig#defaults()}。</p>
     */
    public RunConfig extractRunConfig(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return RunConfig.defaults();
        }
        try {
            Map<?, ?> extMap = objectMapper.readValue(extJson, Map.class);
            Map<?, ?> contextMap = mapFromObject(extMap.get("context_json"));
            // 优先从 context_json.config 读取
            Map<?, ?> configMap = mapFromObject(contextMap.get("config"));
            if (configMap.isEmpty()) {
                // 退到 ext.config(历史路径)
                configMap = mapFromObject(extMap.get("config"));
            }
            if (configMap.isEmpty()) {
                return RunConfig.defaults();
            }
            // 读取三个能力分区:webSearch / codeInterpreter / smartRetrieval
            Map<?, ?> webSearch = readSection(configMap, "webSearch", "web_search");
            Map<?, ?> codeInterpreter = readSection(configMap, "codeInterpreter", "code_interpreter");
            Map<?, ?> smartRetrieval = readSection(configMap, "smartRetrieval", "smart_retrieval");

            boolean webSearchEnabled = readBoolean(webSearch, "enabled", "enabled", false);
            AgentContext.WebSearchConfig webSearchConfig = new AgentContext.WebSearchConfig(
                    readString(webSearch, "backend", "backend", ""),
                    readString(webSearch, "strength", "strength", ""),
                    readBooleanNullable(webSearch, "skipHotCache", "skip_hot_cache"),
                    readBooleanNullable(webSearch, "skipRagPrefetch", "skip_rag_prefetch"),
                    positiveOrNull(readInt(webSearch, "maxResults", "max_results", 0))
            );
            // codeInterpreter 默认开启(保持历史行为兼容)
            boolean codeInterpreterEnabled = readBoolean(codeInterpreter, "enabled", "enabled", true);
            int codeInterpreterMaxCredits = readInt(codeInterpreter, "maxCredits", "max_credits", 0);
            boolean smartRetrievalEnabled = readBoolean(smartRetrieval, "enabled", "enabled", false);

            // 有效来源 = 运行已保存的来源 与 当前权限快照允许来源 的交集。
            // 追问刷新权限快照但不改 context_json.config，角色权限缩小时以交集为准。
            List<String> savedSearchSources = readStringListNullable(webSearch, "sources", "sources");
            List<String> snapshotSearchSources = readStringListNullable(
                    extMap, "allowed_search_sources", "allowed_search_sources");
            List<String> webSearchSources = webSearchEnabled
                    ? intersectSources(savedSearchSources, snapshotSearchSources)
                    : List.of();

            List<String> savedRetrievalSources = smartRetrievalEnabled
                    ? readStringListNullable(smartRetrieval, "sources", "sources")
                    : null;
            List<String> snapshotRetrievalSources = readStringListNullable(
                    extMap, "allowed_retrieval_sources", "allowed_retrieval_sources");
            List<String> retrievalSources;
            if (!smartRetrievalEnabled) {
                retrievalSources = List.of();
            } else {
                retrievalSources = intersectSources(savedRetrievalSources, snapshotRetrievalSources);
                if (snapshotRetrievalSources != null && retrievalSources.isEmpty()) {
                    // 当前权限快照已不允许任何知识库来源，按关闭处理
                    smartRetrievalEnabled = false;
                }
            }

            return new RunConfig(
                    webSearchEnabled,
                    webSearchConfig,
                    codeInterpreterEnabled,
                    // 负值规范化为 0
                    Math.max(0, codeInterpreterMaxCredits),
                    smartRetrievalEnabled,
                    webSearchSources,
                    retrievalSources
            );
        } catch (Exception e) {
            return RunConfig.defaults();
        }
    }

    /**
     * 读取字符串数组字段。字段不存在或为 null 时返回 null（用于区分“省略”与“显式空数组”）。
     */
    private List<String> readStringListNullable(Map<?, ?> parent, String keyCamel, String keySnake) {
        if (parent == null || parent.isEmpty()) {
            return null;
        }
        Object value = parent.get(keyCamel);
        if (value == null) {
            value = parent.get(keySnake);
        }
        if (value == null) {
            return null;
        }
        if (!(value instanceof Collection<?> collection)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : collection) {
            if (item == null) {
                continue;
            }
            String text = String.valueOf(item).trim();
            if (!text.isEmpty()) {
                values.add(text);
            }
        }
        return values;
    }

    /**
     * 计算生效来源：若权限快照给出允许清单，取交集；未给出快照则沿用运行已保存的来源。
     */
    private static List<String> intersectSources(List<String> saved, List<String> allowedBySnapshot) {
        if (allowedBySnapshot == null) {
            return saved == null ? List.of() : List.copyOf(saved);
        }
        if (saved == null) {
            return List.copyOf(allowedBySnapshot);
        }
        List<String> result = new ArrayList<>();
        for (String source : saved) {
            if (allowedBySnapshot.contains(source) && !result.contains(source)) {
                result.add(source);
            }
        }
        return result;
    }

    /** 便捷方法:只取 webSearch 开关。 */
    public boolean extractWebSearchEnabled(String extJson) {
        return extractRunConfig(extJson).webSearchEnabled();
    }

    /** 便捷方法:只取 codeInterpreter 开关。 */
    public boolean extractCodeInterpreterEnabled(String extJson) {
        return extractRunConfig(extJson).codeInterpreterEnabled();
    }

    /** 便捷方法:只取 codeInterpreter 信用额度上限。 */
    public int extractCodeInterpreterMaxCredits(String extJson) {
        return extractRunConfig(extJson).codeInterpreterMaxCredits();
    }

    /** 便捷方法:只取 smartRetrieval 开关。 */
    public boolean extractSmartRetrievalEnabled(String extJson) {
        return extractRunConfig(extJson).smartRetrievalEnabled();
    }

    /**
     * 解析逗号分隔的 provider 列表。
     * 自动去空白,跳过空 token。
     */
    private List<String> parseProviderOrderValue(Object raw) {
        if (raw == null) {
            return List.of();
        }
        String text = String.valueOf(raw).trim();
        if (text.isBlank()) {
            return List.of();
        }
        List<String> providers = new ArrayList<>();
        for (String token : text.split(",")) {
            String provider = token == null ? "" : token.trim();
            if (!provider.isBlank()) {
                providers.add(provider);
            }
        }
        return providers;
    }

    /**
     * 从 ext JSON 中提取布尔值的统一方法,支持多路径查找。
     *
     * <p>查找顺序:</p>
     * <ol>
     *   <li>ext 顶层的 extKey 字段。</li>
     *   <li>ext.context_json 嵌套对象内的 contextKeyCamel(camelCase)。</li>
     *   <li>同样位置的 contextKeySnake(snake_case)。</li>
     * </ol>
     * <p>任一位置为 true 则返回 true(就高合并),全为 false/缺失则返回 false。</p>
     */
    private boolean extractBooleanFromExt(String extJson,
                                          String extKey,
                                          String contextKeyCamel,
                                          String contextKeySnake) {
        if (extJson == null || extJson.isBlank()) {
            return false;
        }
        try {
            Map<?, ?> map = objectMapper.readValue(extJson, Map.class);
            Boolean direct = toBoolean(map.get(extKey));
            // 顶层就为 true 时已可短路返回
            if (Boolean.TRUE.equals(direct)) {
                return true;
            }
            // 否则继续看 context_json 嵌套
            Object contextRaw = map.get("context_json");
            if (!(contextRaw instanceof String contextJson) || contextJson.isBlank()) {
                return Boolean.TRUE.equals(direct);
            }
            Map<?, ?> contextMap = objectMapper.readValue(contextJson, Map.class);
            Boolean contextValue = toBoolean(contextMap.get(contextKeyCamel));
            if (contextValue != null) {
                return contextValue || Boolean.TRUE.equals(direct);
            }
            return Boolean.TRUE.equals(direct) || Boolean.TRUE.equals(toBoolean(contextMap.get(contextKeySnake)));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 容错地把任意对象转成 Map:
     * 已经是 Map 直接返回;若是 JSON 字符串则解析为 Map;其他类型/异常返回空 Map。
     */
    private Map<?, ?> mapFromObject(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return map;
        }
        if (!(raw instanceof String text) || text.isBlank()) {
            return Map.of();
        }
        try {
            Object parsed = objectMapper.readValue(text, Object.class);
            if (parsed instanceof Map<?, ?> map) {
                return map;
            }
            return Map.of();
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * 读取 parent 中指定子节(优先 camelCase,后 snake_case)。
     * 找不到或非 Map 类型则返回空 Map。
     */
    private Map<?, ?> readSection(Map<?, ?> parent, String keyCamel, String keySnake) {
        if (parent == null || parent.isEmpty()) {
            return Map.of();
        }
        Object value = parent.get(keyCamel);
        if (value == null) {
            value = parent.get(keySnake);
        }
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        return Map.of();
    }

    /** 读取布尔字段,缺失或不可解析时返回 defaultValue。 */
    private boolean readBoolean(Map<?, ?> map, String keyCamel, String keySnake, boolean defaultValue) {
        if (map == null || map.isEmpty()) {
            return defaultValue;
        }
        Object value = map.get(keyCamel);
        if (value == null) {
            value = map.get(keySnake);
        }
        Boolean boolValue = toBoolean(value);
        return boolValue == null ? defaultValue : boolValue;
    }

    /**
     * 读取布尔字段,缺失返回 null。
     * 用于 WebSearchConfig 中需要区分"未设置"和"显式 false"的字段。
     */
    private Boolean readBooleanNullable(Map<?, ?> map, String keyCamel, String keySnake) {
        if (map == null || map.isEmpty()) {
            return null;
        }
        Object value = map.get(keyCamel);
        if (value == null) {
            value = map.get(keySnake);
        }
        return toBoolean(value);
    }

    /** 读取字符串字段,缺失返回 defaultValue。返回值已 trim。 */
    private String readString(Map<?, ?> map, String keyCamel, String keySnake, String defaultValue) {
        if (map == null || map.isEmpty()) {
            return defaultValue;
        }
        Object value = map.get(keyCamel);
        if (value == null) {
            value = map.get(keySnake);
        }
        if (value == null) {
            return defaultValue;
        }
        return String.valueOf(value).trim();
    }

    /** 读取整数字段,支持 Number 类型直接转换或字符串解析。 */
    private int readInt(Map<?, ?> map, String keyCamel, String keySnake, int defaultValue) {
        if (map == null || map.isEmpty()) {
            return defaultValue;
        }
        Object value = map.get(keyCamel);
        if (value == null) {
            value = map.get(keySnake);
        }
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    /**
     * 容错地把任意对象转成 Boolean:
     * Boolean 类型直接返回,String 调用 Boolean.parseBoolean,null/其他类型返回 null。
     */
    private Boolean toBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean boolValue) {
            return boolValue;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    /** 正数原样返回,非正数返回 null(用于 maxResults 等"未设置 vs 设置为0"的区分)。 */
    private Integer positiveOrNull(int value) {
        return value > 0 ? value : null;
    }

    /**
     * 计算下一次 TTL 过期时间。
     *
     * @return OffsetDateTime
     */
    public OffsetDateTime nextTtlExpiresAt() {
        return OffsetDateTime.now().plusMinutes(ttlMinutes);
    }

    /**
     * 计算中断状态(WAITING/FAILED/CANCELED)的延长 TTL。
     *
     * <p>失败/暂停的 run 保留较长时间(默认 7 天),便于用户事后查询失败原因或恢复执行。
     * 优先从本地热加载配置读取,允许动态调整;否则用 application.yml 配置或硬编码 7 天默认值。</p>
     */
    public OffsetDateTime nextInterruptedExpiresAt() {
        return OffsetDateTime.now().plusDays(resolveInterruptedTtlDays());
    }

    /**
     * 判断这条运行是否到了该收成过期的时刻。
     *
     * <p>等待中、失败、已取消用的是进入这些状态时延长过的到期时间。已接收、规划中、执行中、
     * 总结中用的是创建时写下的到期时间：到点还没结束，就停掉。等待外部工具作业不按这个时间停，
     * 工具自己的完成或失败再决定运行怎么走。正在取消的运行留给取消收尾。</p>
     */
    public boolean shouldMarkExpired(AgentRun run) {
        if (run == null || run.getTtlExpiresAt() == null) {
            return false;
        }
        AgentRunStatus status = run.getStatus();
        if (status != AgentRunStatus.WAITING
                && status != AgentRunStatus.FAILED
                && status != AgentRunStatus.CANCELED
                && status != AgentRunStatus.RECEIVED
                && status != AgentRunStatus.PLANNING
                && status != AgentRunStatus.EXECUTING
                && status != AgentRunStatus.SUMMARIZING) {
            return false;
        }
        return OffsetDateTime.now().isAfter(run.getTtlExpiresAt());
    }

    /**
     * 对象转 JSON 字符串。
     *
     * @param obj 任意对象
     * @return JSON 字符串（失败时返回 {}）
     */
    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * 生成下一条事件序号（Redis-only, fail-fast）。
     * <p>
     * 设计说明：
     * 1. 使用 setIfAbsent 初始化 key，避免首次写入时 key 不存在；
     * 2. 使用 INCR 实现原子递增；
     * 3. 每次刷新 TTL，确保 run 生命周期内 key 有效；
     * 4. 任一环节异常直接抛错，不做 DB 回退，避免“看似可用但可能乱序”的隐患。
     *
     * @param runId 任务 ID
     * @return 下一序号
     */
    private int nextSeq(String runId) {
        String key = eventSeqKey(runId);
        try {
            Long next = redisTemplate.opsForValue().increment(key);
            if (next == null) {
                throw new IllegalStateException("Redis INCR returned null");
            }
            redisTemplate.expire(key, Duration.ofMinutes(ttlMinutes));
            if (next == 1L) {
                int dbMax = databaseMaxSeq(runId);
                if (dbMax >= 1) {
                    redisTemplate.opsForValue().set(
                            key, Integer.toString(dbMax), Duration.ofMinutes(ttlMinutes));
                    next = redisTemplate.opsForValue().increment(key);
                    if (next == null) {
                        throw new IllegalStateException("Redis INCR returned null");
                    }
                    redisTemplate.expire(key, Duration.ofMinutes(ttlMinutes));
                }
            }
            if (next > Integer.MAX_VALUE) {
                throw new IllegalStateException("Event seq overflow: " + next);
            }
            return next.intValue();
        } catch (RuntimeException e) {
            String msg = String.format("Next seq generation failed (Redis only): runId=%s", runId);
            log.error(msg, e);
            throw new IllegalStateException(msg, e);
        }
    }

    private void reseedEventSeqFromDatabase(String runId) {
        String key = eventSeqKey(runId);
        redisTemplate.opsForValue().set(
                key, Integer.toString(databaseMaxSeq(runId)), Duration.ofMinutes(ttlMinutes));
    }

    private int databaseMaxSeq(String runId) {
        Integer max = eventMapper.findMaxSeq(runId);
        return max == null ? 0 : max;
    }

    /**
     * 只有现有事件表 {@code (run_id, seq)} 唯一约束冲突才允许序号重试。
     * 沿原因链确认 SQLState 为 {@code 23505}，且约束名为
     * {@code alphafrog_agent_run_event_run_id_seq_key}。归档表同形状唯一约束不进入重试。
     */
    static boolean isRunSeqConflict(RuntimeException failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof PSQLException psql) {
                if ("23505".equals(psql.getSQLState())
                        && psql.getServerErrorMessage() != null
                        && "alphafrog_agent_run_event_run_id_seq_key"
                        .equals(psql.getServerErrorMessage().getConstraint())) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 组装 run 对应的 Redis 事件序号 key。
     *
     * @param runId 任务 ID
     * @return Redis key
     */
    private String eventSeqKey(String runId) {
        return EVENT_SEQ_KEY_PREFIX + runId;
    }

    /**
     * 从 ext JSON 里读取指定字段，缺失或异常时返回空字符串。
     *
     * @param extJson ext 字段 JSON
     * @param field   目标字段名
     * @return 字段值字符串
     */
    private String extractField(String extJson, String field) {
        if (extJson == null || extJson.isBlank()) {
            return "";
        }
        try {
            Map<?, ?> map = objectMapper.readValue(extJson, Map.class);
            Object v = map.get(field);
            return v == null ? "" : String.valueOf(v);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 新 Run 只冻结创建瞬间的有效开关。Nacos 尚未形成可信热配置时保持关闭，
     * 避免启动种子文件或应用默认值提前启用持久工作区。
     */
    private boolean resolvePythonWorkspaceEnabled() {
        if (!llmLocalConfigLoader.hotConfigIsAuthoritative()) {
            return false;
        }
        return Optional.ofNullable(llmLocalConfigLoader.current())
                .flatMap(value -> value)
                .map(AgentLlmProperties::getAgent)
                .map(AgentLlmProperties.Agent::getPythonWorkspace)
                .map(AgentLlmProperties.PythonWorkspace::getEnabled)
                .orElse(pythonWorkspaceEnabled);
    }

    private String resolvePromptSetExperimentId() {
        String configured = Optional.ofNullable(llmLocalConfigLoader.current())
                .flatMap(value -> value)
                .map(AgentLlmProperties::getPromptSetExperimentId)
                .orElse(promptSetExperimentId);
        return configured == null ? "" : configured.trim();
    }

    /**
     * 解析中断状态 run 的 TTL 天数。
     *
     * <p>优先级:</p>
     * <ol>
     *   <li>本地热加载配置 {@code agent.llm.runtime.resume.interruptedTtlDays}(支持热更新)</li>
     *   <li>application.yml 中 {@code agent.run.interrupted-ttl-days}</li>
     *   <li>硬编码 7 天默认值</li>
     * </ol>
     */
    private int resolveInterruptedTtlDays() {
        return interruptedTtlDaysWithSource().value();
    }

    /** 中断 Run 存活期读数：生效值与来源层级（hot_config|property|default）。 */
    public record InterruptedTtlDaysWithSource(int value, String source) { }

    /**
     * 中断 Run 存活期的生效值与来源，供回读端点展示；{@link #resolveInterruptedTtlDays()} 委托到这里，
     * 解析路径只有一份。
     *
     * <p>来源层级与 {@link #resolveInterruptedTtlDays()} 的三级优先级一致：热配置 →
     * {@code agent.run.interrupted-ttl-days} 属性 → 代码默认。上层给了不合法的值（≤0）时按既有
     * 行为落到下一层，读数里报的就是实际生效的那一层。</p>
     */
    public InterruptedTtlDaysWithSource interruptedTtlDaysWithSource() {
        int local = llmLocalConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getResume)
                .map(AgentLlmProperties.Resume::getInterruptedTtlDays)
                .orElse(0);
        if (local > 0) {
            return new InterruptedTtlDaysWithSource(local, "hot_config");
        }
        if (interruptedTtlDays > 0) {
            return new InterruptedTtlDaysWithSource(interruptedTtlDays, "property");
        }
        return new InterruptedTtlDaysWithSource(7, "default");
    }

    /**
     * 解析 checkpoint 版本号,空白则返回 "v1"。
     * 主要供 createRun 时写入 ext.checkpoint_version 用。
     */
    private String resolveCheckpointVersion() {
        String version = checkpointVersion == null ? "" : checkpointVersion.trim();
        if (version.isBlank()) {
            return "v1";
        }
        return version;
    }

    /**
     * Run 级能力配置聚合结果。
     *
     * @param webSearchEnabled          网页搜索是否启用
     * @param webSearchConfig           网页搜索详细配置(backend / strength 等)
     * @param codeInterpreterEnabled    代码解释器是否启用(默认 true,保持历史行为兼容)
     * @param codeInterpreterMaxCredits 代码解释器的信用额度上限(0 表示不限)
     * @param smartRetrievalEnabled     智能检索是否启用
     * @param webSearchSources          生效的网页搜索渠道清单
     * @param retrievalSources          生效的知识库文档类型清单
     */
    public record RunConfig(
            boolean webSearchEnabled,
            AgentContext.WebSearchConfig webSearchConfig,
            boolean codeInterpreterEnabled,
            int codeInterpreterMaxCredits,
            boolean smartRetrievalEnabled,
            List<String> webSearchSources,
            List<String> retrievalSources
    ) {
        public RunConfig(
                boolean webSearchEnabled,
                AgentContext.WebSearchConfig webSearchConfig,
                boolean codeInterpreterEnabled,
                int codeInterpreterMaxCredits,
                boolean smartRetrievalEnabled
        ) {
            this(webSearchEnabled, webSearchConfig, codeInterpreterEnabled,
                    codeInterpreterMaxCredits, smartRetrievalEnabled, List.of(), List.of());
        }

        /**
         * 默认配置:webSearch 关、codeInterpreter 开(兼容历史)、smartRetrieval 关。
         * 用于 ext 解析失败时的安全保护。
         */
        public static RunConfig defaults() {
            return new RunConfig(false, AgentContext.WebSearchConfig.empty(), true, 0, false,
                    List.of(), List.of());
        }
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private FrozenWorkspaceRestore freezeWorkspaceRestore(
            String userId, String workspaceRestoreVersionId, String workspaceRestoreLogicalWorkspaceId) {
        String versionId = requireUuidOrNull(workspaceRestoreVersionId, "workspaceRestoreVersionId");
        String logicalId = requireUuidOrNull(
                workspaceRestoreLogicalWorkspaceId, "workspaceRestoreLogicalWorkspaceId");
        if (versionId == null && logicalId == null) {
            return null;
        }
        if (workspaceArchiveVersionMapper == null) {
            throw new IllegalStateException("无法核验工作区归档版本");
        }
        WorkspaceArchiveVersion version = versionId != null
                ? workspaceArchiveVersionMapper.findById(versionId)
                : workspaceArchiveVersionMapper.findLatestRecoverable(logicalId);
        if (version == null
                || version.getVersionId() == null || version.getVersionId().isBlank()
                || version.getLogicalWorkspaceId() == null || version.getLogicalWorkspaceId().isBlank()
                || version.getObjectKey() == null || version.getObjectKey().isBlank()) {
            throw new IllegalArgumentException("找不到可恢复的工作区归档版本");
        }
        if (logicalId != null && !sameUuid(logicalId, version.getLogicalWorkspaceId())) {
            throw new IllegalArgumentException("工作区归档版本不属于指定的逻辑工作区");
        }
        if (!Objects.equals(userId, version.getUserId())) {
            throw new IllegalArgumentException("禁止跨账号恢复工作区归档");
        }
        if (version.getStatus() == null || !RECOVERABLE_ARCHIVE_STATUSES.contains(version.getStatus())) {
            throw new IllegalArgumentException("工作区归档版本当前不可恢复");
        }
        return new FrozenWorkspaceRestore(
                version.getVersionId(),
                version.getLogicalWorkspaceId(),
                version.getObjectKey(),
                version.getArchiveSha256() == null ? "" : version.getArchiveSha256());
    }

    private static String requireUuidOrNull(String raw, String field) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(field + " 不是合法 UUID");
        }
    }

    private static boolean sameUuid(String left, String right) {
        try {
            return UUID.fromString(left).equals(UUID.fromString(right));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private record FrozenWorkspaceRestore(
            String versionId, String logicalWorkspaceId, String objectKey, String archiveSha256) {
    }

}
