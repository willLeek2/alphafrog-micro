package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.backtest.BacktestLedgerArtifactValidator;
import world.willfrog.agent.platform.backtest.BacktestSceneSupport;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCostTreeAggregate;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.form.RootFormLock;
import world.willfrog.agent.platform.mapper.AgentRunLlmCallCostMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.exception.RunInterruptedException;
import world.willfrog.agent.platform.dataanalysis.PythonRepairContext;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.input.PromptMessage;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.MemberCompletionResult;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupIdentity;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDraft;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.wait.WaitSuspensionRequest;
import world.willfrog.agent.platform.wait.WaitSuspensionResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.workflow.TodoItem;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.common.racing.error.RacingFailure;
import world.willfrog.agentlangchain.extension.ImmediateOutcome;
import world.willfrog.agentlangchain.extension.ModelCallIdentity;
import world.willfrog.agentlangchain.extension.ReleaseBatch;
import world.willfrog.agentlangchain.extension.ReleaseMemberFacts;
import world.willfrog.agentlangchain.extension.RunReleasePolicy;
import world.willfrog.agentlangchain.extension.StageModelExtension;
import world.willfrog.agentlangchain.prompt.ToolCapabilityPromptRenderer;
import world.willfrog.agentlangchain.tooljob.ToolResultRecordedEventPublisher;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agentlangchain.control.dualpool.DualPoolSchedulerSettings;
import world.willfrog.agentlangchain.control.dualpool.FrozenEffectiveSettings;
import world.willfrog.agent.platform.asynctask.AsyncToolTaskKind;
import world.willfrog.agent.tools.registry.AgentToolRegistry;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 新调度器版本（DUAL_POOL_V2）的节点分段执行器：LINEAR 与 DAG 共用同一份模型与工具循环。
 *
 * <p>正常领取发一次模型请求。尚未派发的整轮工具请求超过上限时，最多增加两次模型修正，
 * 每次仍检查取消和原运行预算。回复里没有工具请求，这个节点就到此结束；有合法工具请求，
 * 就先把整组请求、检查点和下一条等待分段原子写进数据库，再逐个派发。派发完成后本线程立刻交还
 * 节点执行名额，不在原分段里继续跑模型——下一位 Worker 会按同一份检查点把会话接回来。</p>
 *
 * <p>它和旧版本执行路径最要紧的差别在这里：旧路径是 LangChain4j 的自动工具循环，框架拿到回复就直接
 * 执行工具；那时外部副作用已经发生，而「这次调用属于哪个节点、哪一段、第几个成员」还没有落库。
 * 新路径把顺序倒过来——先存整组，再执行工具。</p>
 *
 * <p>结果按成员原始序号接回：模型回复里的工具请求顺序就是成员序号顺序，恢复时按号读回并逐条拼成
 * 工具结果消息，所以「结果数量、身份和顺序与原模型回复一致」不依赖完成先后。</p>
 */
@Component
@Slf4j
public class DualPoolWaitGroupNodeExecutor {

    private static final String KIND_TODO = "TODO";
    /** 单循环直接执行路径的分段种类，与协调侧 DIRECT_LOOP 工作项一致。 */
    private static final String KIND_DIRECT_LOOP = "DIRECT_LOOP";
    static final String EVENT_DIRECT_LOOP_LIMIT = "DIRECT_LOOP_LIMIT";
    static final String REASON_MAX_TURNS_EXCEEDED = "direct_loop_max_turns_exceeded";
    static final String REASON_COST_BUDGET_EXCEEDED = "direct_loop_cost_budget_exceeded";
    static final int DEFAULT_DIRECT_MAX_TURNS = 20;
    static final double DEFAULT_DIRECT_MAX_COST_USD = 5.0;
    /** 子代理工具在模型可见目录里的名字。 */
    private static final List<String> SUB_AGENT_TOOL_NAMES = List.of("spawnSubAgent", "waitForSubAgent");
    /** 模型没有给出工具调用身份时，工具结果消息用的占位名字；只在本组内配对使用。 */
    private static final String SYNTHETIC_CALL_ID_PREFIX = "waitcall-";
    /** 只修正尚未执行的准入错误，避免模型反复违规长期占用节点线程。 */
    private static final int MAX_TOOL_ADMISSION_CORRECTIONS = 2;
    /** 修复回合后置条件点名要求的工具：模型必须在修复回合里真的重新执行一次。 */
    private static final String PYTHON_TOOL_NAME = ToolJobAnchor.EXECUTE_PYTHON_TOOL;
    /** 回测尾节点发现缺少校验产物时注入的修复说明，要求模型重新调用沙箱记账辅助库。 */
    static final String BACKTEST_TAIL_REPAIR_INSTRUCTION =
            "规则分仓回测还没有通过记账辅助库写出校验产物。请调用 executePython，同时挂载 dataset_ids=\"1\" "
                    + "与行情导出对应的 manifest_ids，用 af_backtest_ledger 写出「规则分仓回测汇总.json」和"
                    + "「规则分仓完整交易记录.json」；若策略违反实际交易手数规则，则写出「规则分仓回测违规回执.json」。"
                    + "不要自制表格绕过辅助库。脚本必须按下面方式构造账本：\n"
                    + "from af_backtest_ledger import BacktestLedger\n"
                    + "ledger = BacktestLedger()\n"
                    + "公开方法签名：set_price_mode(mode: str) -> None；advance_to(date: str) -> None；"
                    + "get_cash() -> Decimal；get_position(ts_code: str) -> dict；"
                    + "get_available_qty(ts_code: str) -> int；get_total_value() -> Decimal；"
                    + "get_trading_days() -> list[str]；load_market_bars(ts_codes, start, end, columns=None)；"
                    + "buy(ts_code, qty, *, date=None) -> TradeResult；sell(ts_code, qty, *, date=None) -> TradeResult。"
                    + "date 只能用关键字传入，买卖方法禁止传入 price。"
                    + "abort_lot_size_violation 是实例方法，调用 ledger.abort_lot_size_violation(detail) "
                    + "或 ledger.abort_lot_size_violation(message, detail)。export() -> None。"
                    + "TradeResult 字段：executed, skip_reason, filled_qty, price, commission。";

    private final AgentPromptService promptService;
    @Autowired
    private AgentPromptTextReader promptTexts;
    @Autowired
    private ToolPromptCatalog toolPrompts;
    @Autowired
    private RootTreeCallBudget rootTreeCallBudget;
    @Autowired(required = false)
    private world.willfrog.agent.platform.mapper.AgentRunMapper agentRunMapper;
    /** 根树模型调用成本明细：direct 形态的最大轮数与费用上限按根运行累计读取。 */
    @Autowired(required = false)
    private AgentRunLlmCallCostMapper agentRunLlmCallCostMapper;
    /** 热配置读取入口：direct 形态的两个上限每次模型回合前读取当前快照。 */
    @Autowired(required = false)
    private AgentLlmLocalConfigLoader agentLlmConfigLoader;
    /** 事件写入：direct 形态触发上限时写 DIRECT_LOOP_LIMIT 事件。 */
    @Autowired(required = false)
    private AgentRunEventService eventService;
    @Autowired
    private ToolResultRecordedEventPublisher resultEvents;
    private final LangchainRunExecutionGuard executionGuard;
    private final WaitGroupStore waitGroupStore;
    /** 工作项存储：内联执行期间每个模型回合前续租一次当前分段。测试未注入时跳过续租。 */
    private final NodeWorkItemStore workItemStore;
    /** 领取租约时长：与领取分段时用的是同一个配置值。 */
    private final Duration claimLease;
    private final NodeToolDispatcher toolDispatcher;
    private final ObjectProvider<PersistentSubAgentToolBridge> subAgentBridge;
    private final PlatformTransactionManager transactionManager;
    private final ResumedSegmentPublisher resumedSegmentPublisher;
    private final ObjectMapper objectMapper;
    /** 阶段模型扩展：普通构建里什么都不接管，带预置数据的 Run 按调用身份拿脚本模型。 */
    private StageModelExtension stageModelExtension = StageModelExtension.NONE;
    /** 修复回合判定器：恢复分段开始前从任务行现算；测试与不接任务存储的调用点保持为空。 */
    private PythonRepairRoundPlanner pythonRepairRoundPlanner;
    /** 规则分仓回测尾节点核验：普通运行不注入，保持为空。 */
    @Autowired(required = false)
    private BacktestLedgerArtifactValidator backtestLedgerArtifactValidator;
    /** 等待组成员上限按组读取：这个值允许在运行期改，改完只影响之后新建的等待组。 */
    private final DualPoolSchedulerSettings settings;
    private final int maxMemberResultChars;
    private final long memberPollDelayMs;

    @Autowired
    public DualPoolWaitGroupNodeExecutor(AgentPromptService promptService,
                                         LangchainRunExecutionGuard executionGuard,
                                         WaitGroupStore waitGroupStore,
                                         NodeWorkItemStore workItemStore,
                                         NodeToolDispatcher toolDispatcher,
                                         ObjectProvider<PersistentSubAgentToolBridge> subAgentBridge,
                                         PlatformTransactionManager transactionManager,
                                         ResumedSegmentPublisher resumedSegmentPublisher,
                                         ObjectMapper objectMapper,
                                         DualPoolSchedulerSettings settings,
                                         @Value("${agent.langchain.dual-pool.wait-group.max-member-result-chars:1048576}")
                                         int maxMemberResultChars,
                                         @Value("${agent.langchain.dual-pool.wait-group.member-poll-delay-ms:2000}")
                                         long memberPollDelayMs,
                                         @Value("${agent.langchain.dual-pool.node-worker.claim-lease-seconds:300}")
                                         long claimLeaseSeconds,
                                         FrozenEffectiveSettings frozenEffectiveSettings) {
        this.promptService = promptService;
        this.executionGuard = executionGuard;
        this.waitGroupStore = waitGroupStore;
        this.workItemStore = workItemStore;
        this.claimLease = Duration.ofSeconds(Math.max(1L, claimLeaseSeconds));
        this.toolDispatcher = toolDispatcher;
        this.subAgentBridge = subAgentBridge;
        this.transactionManager = transactionManager;
        this.resumedSegmentPublisher = resumedSegmentPublisher;
        this.objectMapper = objectMapper;
        this.settings = settings;
        this.maxMemberResultChars = Math.max(1, maxMemberResultChars);
        this.memberPollDelayMs = Math.max(1L, memberPollDelayMs);
        // 登记归一化之后真正在用的值，读数才不会报出一个这里根本没有采用的数。
        String component = "DualPoolWaitGroupNodeExecutor";
        frozenEffectiveSettings.register(DualPoolSchedulerSettings.KEY_WAIT_GROUP_MAX_MEMBER_RESULT_CHARS,
                component, this.maxMemberResultChars);
        frozenEffectiveSettings.register(DualPoolSchedulerSettings.KEY_WAIT_GROUP_MEMBER_POLL_DELAY_MS,
                component, this.memberPollDelayMs);
    }

    /** 旧调用点的构造方式只用于不含持久子代理的节点测试。 */
    DualPoolWaitGroupNodeExecutor(AgentPromptService promptService,
                                  LangchainRunExecutionGuard executionGuard,
                                  WaitGroupStore waitGroupStore,
                                  NodeToolDispatcher toolDispatcher,
                                  ResumedSegmentPublisher resumedSegmentPublisher,
                                  ObjectMapper objectMapper,
                                  DualPoolSchedulerSettings settings,
                                  int maxMemberResultChars,
                                  long memberPollDelayMs,
                                  FrozenEffectiveSettings frozenEffectiveSettings) {
        this(promptService, executionGuard, waitGroupStore, null, toolDispatcher, null, null,
                resumedSegmentPublisher, objectMapper, settings, maxMemberResultChars, memberPollDelayMs,
                300L, frozenEffectiveSettings);
    }

    /** 不含持久子代理、但要观察租约续租的节点测试。 */
    DualPoolWaitGroupNodeExecutor(AgentPromptService promptService,
                                  LangchainRunExecutionGuard executionGuard,
                                  WaitGroupStore waitGroupStore,
                                  NodeWorkItemStore workItemStore,
                                  NodeToolDispatcher toolDispatcher,
                                  ResumedSegmentPublisher resumedSegmentPublisher,
                                  ObjectMapper objectMapper,
                                  DualPoolSchedulerSettings settings,
                                  int maxMemberResultChars,
                                  long memberPollDelayMs,
                                  FrozenEffectiveSettings frozenEffectiveSettings) {
        this(promptService, executionGuard, waitGroupStore, workItemStore, toolDispatcher, null, null,
                resumedSegmentPublisher, objectMapper, settings, maxMemberResultChars, memberPollDelayMs,
                300L, frozenEffectiveSettings);
    }

    @Autowired(required = false)
    public void setStageModelExtension(StageModelExtension stageModelExtension) {
        this.stageModelExtension = stageModelExtension == null ? StageModelExtension.NONE : stageModelExtension;
    }

    /** 修复回合判定器：从同一次节点尝试的任务行计算；测试与不接任务存储的调用点保持为空。 */
    @Autowired(required = false)
    public void setPythonRepairRoundPlanner(PythonRepairRoundPlanner pythonRepairRoundPlanner) {
        this.pythonRepairRoundPlanner = pythonRepairRoundPlanner;
    }

    /**
     * 恢复分段开始前的修复回合判定。
     *
     * <p>由调度侧在跑这一段之前调用：拿到修复回合时先发节点修复事件，再把判定随分段传入执行器。
     * 不接任务存储时返回空判定，保持原有执行行为。</p>
     */
    public PythonRepairRound planPythonRepair(NodeWorkItemIdentity identity) {
        if (pythonRepairRoundPlanner == null) {
            return PythonRepairRound.none(null);
        }
        return pythonRepairRoundPlanner.plan(identity);
    }

    /**
     * 成员刚转后台时的第一次查询时间。
     *
     * <p>库里的待查索引只收录「执行中且写了下次查询时间」的成员，所以派发成功时必须写一个时间，
     * 否则这个成员永远不会被结果接收方扫到。</p>
     */
    private OffsetDateTime firstPollAt() {
        return OffsetDateTime.now().plusNanos(memberPollDelayMs * 1_000_000L);
    }

    /**
     * 一次分段执行的输入。
     *
     * @param identity       当前执行分段的五字段身份
     * @param versions       当前分段上的四类版本
     * @param claimant       当前分段的领取者
     * @param request        这条 Run 的模型、工具目录与用户目标
     * @param todo           这一段所属的逻辑节点
     * @param completedTodos 走到这个节点之前已经完成的节点
     * @param datasetRefs    跨节点数据引用
     * @param payload        当前分段载荷（首段由协调回合写入，后续段由上一次挂起写入）
     * @param pythonRepair   恢复分段开始前的修复回合判定；不涉及修复时为空判定
     */
    /** 分段的形态：待办节点分段，或单循环直接执行分段。 */
    public enum SegmentMode {
        /** 两阶段计划里的一个待办节点。 */
        TODO,
        /** 单循环直接执行：没有待办节点、已完成节点与跨节点数据引用。 */
        DIRECT
    }

    public record SegmentExecution(NodeWorkItemIdentity identity,
                                   NodeWorkItemVersions versions,
                                   String claimant,
                                   LangchainWorkflowRequest request,
                                   TodoItem todo,
                                   List<LangchainCompletedTodo> completedTodos,
                                   Map<String, String> datasetRefs,
                                   JsonNode payload,
                                   PythonRepairRound pythonRepair,
                                   SegmentMode mode) {

        public SegmentExecution {
            if (identity == null || versions == null || request == null) {
                throw new IllegalArgumentException("分段执行必须带身份、版本与请求");
            }
            SegmentMode effectiveMode = mode == null ? SegmentMode.TODO : mode;
            if (effectiveMode == SegmentMode.TODO && todo == null) {
                throw new IllegalArgumentException("分段执行必须带身份、版本、请求与节点");
            }
            if (effectiveMode == SegmentMode.DIRECT) {
                if (todo != null) {
                    throw new IllegalArgumentException("直接执行分段不能带待办节点");
                }
                if (completedTodos != null && !completedTodos.isEmpty()) {
                    throw new IllegalArgumentException("直接执行分段不能带已完成节点");
                }
                if (datasetRefs != null && !datasetRefs.isEmpty()) {
                    throw new IllegalArgumentException("直接执行分段不能带跨节点数据引用");
                }
            }
            mode = effectiveMode;
            completedTodos = completedTodos == null ? List.of() : List.copyOf(completedTodos);
            datasetRefs = datasetRefs == null ? Map.of() : Map.copyOf(datasetRefs);
            payload = payload == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    : payload;
            pythonRepair = pythonRepair == null ? PythonRepairRound.none(null) : pythonRepair;
        }

        /** 不涉及修复判定的分段：保持原有调用方式。 */
        public SegmentExecution(NodeWorkItemIdentity identity,
                                NodeWorkItemVersions versions,
                                String claimant,
                                LangchainWorkflowRequest request,
                                TodoItem todo,
                                List<LangchainCompletedTodo> completedTodos,
                                Map<String, String> datasetRefs,
                                JsonNode payload) {
            this(identity, versions, claimant, request, todo, completedTodos, datasetRefs, payload, null,
                    SegmentMode.TODO);
        }

        /** 带修复判定、不带形态的待办节点分段。 */
        public SegmentExecution(NodeWorkItemIdentity identity,
                                NodeWorkItemVersions versions,
                                String claimant,
                                LangchainWorkflowRequest request,
                                TodoItem todo,
                                List<LangchainCompletedTodo> completedTodos,
                                Map<String, String> datasetRefs,
                                JsonNode payload,
                                PythonRepairRound pythonRepair) {
            this(identity, versions, claimant, request, todo, completedTodos, datasetRefs, payload,
                    pythonRepair, SegmentMode.TODO);
        }

        /** 单循环直接执行分段：不带待办节点、已完成节点与数据引用，也不启用修复回合。 */
        public static SegmentExecution direct(NodeWorkItemIdentity identity,
                                              NodeWorkItemVersions versions,
                                              String claimant,
                                              LangchainWorkflowRequest request,
                                              JsonNode payload) {
            return new SegmentExecution(identity, versions, claimant, request, null, List.of(), Map.of(),
                    payload, PythonRepairRound.none(null), SegmentMode.DIRECT);
        }
    }

    /** 一次分段执行的结果。 */
    public sealed interface Outcome {

        /** 这个节点完成了：调用方把这份分段结果按四类版本条件提交。 */
        record Completed(Map<String, Object> resultPatch) implements Outcome {
        }

        /** 这一段把整组工具交了出去：分段已经结束，节点还没完成。 */
        record Suspended(long groupId, int modelTurn, int nextSegmentSequence, int memberCount)
                implements Outcome {
        }

        /** 这一段已经不在调用方手里：一行都没写，调用方什么都不要做。 */
        record NotOwned(String detail) implements Outcome {
        }
    }

    /** 重建历史上下文前检查成员的持久发送阻止原因，命中后直接结束节点。 */
    public ModelSendBlockedException resumeSendBlock(NodeWorkItemIdentity identity, JsonNode payload) {
        NodeSegmentCheckpoint checkpoint = NodeSegmentCheckpoint.read(payload);
        if (checkpoint == null || checkpoint.resumeGroupTurn() == null) return null;
        WaitGroup group = waitGroupStore.findGroup(new WaitGroupIdentity(
                previousSegmentIdentity(identity), checkpoint.resumeGroupTurn())).orElse(null);
        if (group == null) return null;
        List<WaitMember> members = waitGroupStore.listMembers(group.getId());
        if (members.isEmpty() || members.stream().anyMatch(member -> !member.terminal())) return null;
        for (WaitMember member : members) {
            var blocked = blockedMemberResult(member.getResultRefJson());
            if (blocked != null) return blocked;
        }
        return null;
    }

    /** 跑完一个分段。抛出的是控制信号与基础设施异常，业务失败都走 {@link Outcome}。 */
    public Outcome executeSegment(SegmentExecution input) {
        NodeSegmentCheckpoint stored = null;
        try {
            stored = NodeSegmentCheckpoint.read(input.payload());
            return executePreparedSegment(input, stored);
        } catch (RuntimeException exception) {
            ModelSendBlocked blocked = ModelSendBlocks.find(exception).orElse(null);
            if (blocked == null) {
                throw exception;
            }
            NodeSegmentCheckpoint checkpoint = stored == null
                    ? new NodeSegmentCheckpoint(0, null, List.of(), 0) : stored;
            return new Outcome.Completed(failurePatch(input, checkpoint,
                    blocked.code(), ModelSendBlocks.failureMetadata(blocked)));
        } finally {
            // 修复上下文只属于这一个分段：线程接着去跑别的运行时不能带着上一条 Run 的失败指纹。
            AgentContext.clearPythonRepairContext();
            AgentContext.clearPythonRefineAttempt();
        }
    }

    private Outcome executePreparedSegment(SegmentExecution input, NodeSegmentCheckpoint stored) {
        List<PromptMessage> messages = new ArrayList<>();
        NodeSegmentCheckpoint checkpoint;
        if (stored == null) {
            messages.addAll(initialMessages(input));
            checkpoint = NodeSegmentCheckpoint.withPromptMessages(0, null, messages, 0);
        } else {
            messages.addAll(stored.snapshot());
            if (stored.resumeGroupTurn() != null) {
                appendMemberResults(messages, input, stored.resumeGroupTurn());
            }
            checkpoint = stored;
        }
        PythonRepairRound repairRound = input.pythonRepair() == null
                ? PythonRepairRound.none(null) : input.pythonRepair();
        boolean repairRoundActive = false;
        int repairAttempt = 0;
        if (repairRound instanceof PythonRepairRound.Exhausted exhausted) {
            // 第三次可修复失败：不再请模型修改，直接按原因码结束节点。
            return new Outcome.Completed(failurePatch(input, checkpoint,
                    exhausted.reasonCode(), exhausted.failureMetadata()));
        }
        if (repairRound instanceof PythonRepairRound.TerminalFailure terminal) {
            // 沙箱真实终态失败但不属可修复类型（超时、可重试、基础设施故障）：按普通失败结束节点。
            return new Outcome.Completed(failurePatch(input, checkpoint, terminal.reasonCode(), null));
        }
        if (repairRound instanceof PythonRepairRound.Repair repair) {
            // 修复回合里模型被原地拒绝（例如原样重放被拦下）后重新拿到回合的分段仍属同一轮修复：
            // 后置条件照旧生效，但不重复追加修复说明——说明在上一次分段挂起前已经随消息保存。
            repairRoundActive = true;
            repairAttempt = repair.attempt();
            if (repair.roundStart() && repair.instruction() != null) {
                messages.add(PromptMessage.user(repair.instruction()));
            }
            activateRepairContext(repair.context(), repair.attempt());
        } else if (repairRound instanceof PythonRepairRound.None none) {
            // 不在修复回合，但同一次节点尝试里已有失败时仍要装上指纹集合：拦住换调用标识原样重放。
            activateRepairContext(none.context(), null);
        }
        boolean repairExecutionSatisfied = false;
        // 准入修正计数独立于循环轮次：纯内联回合会让同一分段连续跑多个模型回合，
        // 不能把正常的模型回合算成一次修正机会。
        int admissionCorrections = 0;
        for (;;) {
            ensureRunnable(input.request());
            // 内联执行会让同一个分段连续跑多个模型回合，每个回合开始前续租一次领取；续不上就放弃写回。
            if (!renewClaimLease(input)) {
                return new Outcome.NotOwned("claim_lease_renewal_rejected:" + input.identity().describe());
            }
            // direct 形态的形态专属上限：每次模型回合前按根运行累计的轮数与费用判断。
            Map<String, Object> directLimitFailure = directLimitFailure(input, checkpoint);
            if (directLimitFailure != null) {
                return new Outcome.Completed(directLimitFailure);
            }
            // 同一次请求的提示和准入使用同一个配置值，避免热更新使两者不一致。
            int maxMembers = settings.waitGroupMaxMembers().intValue();
            AiMessage reply;
            try {
                reply = chatOnce(input, messages, checkpoint.modelTurn(), maxMembers);
            } catch (RunBudgetException budget) {
                return new Outcome.Completed(failurePatch(input, checkpoint,
                        "run_budget_exceeded", LangchainTodoNodeExecutor.extractBudgetFailureMetadata(budget)));
            }
            List<ToolExecutionRequest> calls = toolRequests(reply);
            if (calls.isEmpty()) {
                if (repairRoundActive && !repairExecutionSatisfied) {
                    // 修复回合要求模型真的重新执行一次工具验证修改。只给文字说明不算完成，
                    // 按明确的失败原因结束节点，与第一版的修复后置条件口径一致。
                    Map<String, Object> metadata = new LinkedHashMap<>();
                    metadata.put("python_repair_postcondition_failed", true);
                    metadata.put("required_tool", PYTHON_TOOL_NAME);
                    metadata.put("repair_attempt", repairAttempt);
                    return new Outcome.Completed(failurePatch(input, checkpoint,
                            "python_repair_execute_required", metadata));
                }
                if (shouldInterceptBacktestTail(input)) {
                    int persistedRepairs = countBacktestTailRepairs(messages);
                    if (persistedRepairs >= BacktestLedgerArtifactValidator.MAX_TAIL_REPAIR_ATTEMPTS) {
                        return new Outcome.Completed(failurePatch(input, checkpoint,
                                "backtest_ledger_artifacts_missing_or_invalid", null));
                    }
                    messages.add(PromptMessage.runtimeData(UserMessage.from(BACKTEST_TAIL_REPAIR_INSTRUCTION)));
                    checkpoint = NodeSegmentCheckpoint.withPromptMessages(checkpoint.modelTurn() + 1, null,
                            messages, checkpoint.toolCallsUsed());
                    continue;
                }
                return new Outcome.Completed(turnResultPatch(input, checkpoint, reply.text()));
            }
            if (calls.size() > maxMembers) {
                if (admissionCorrections >= MAX_TOOL_ADMISSION_CORRECTIONS) {
                    return new Outcome.Completed(failurePatch(input, checkpoint,
                            "wait_group_member_limit_exceeded:" + calls.size() + "/" + maxMembers, null));
                }
                appendAdmissionRefusals(messages, reply, calls, maxMembers);
                admissionCorrections++;
                // 拒绝的调用没有执行，不计工具次数；模型修正仍使用新的回合身份和预算。
                checkpoint = NodeSegmentCheckpoint.withPromptMessages(checkpoint.modelTurn() + 1, null,
                        messages, checkpoint.toolCallsUsed());
                continue;
            }
            BatchResult batch = executeToolBatch(input, checkpoint, messages, reply, calls);
            if (batch.outcome() != null) {
                return batch.outcome();
            }
            repairExecutionSatisfied |= batch.pythonJobStarted();
            checkpoint = batch.checkpoint();
        }
    }

    /**
     * 最后一个待办节点结束前：回测运行若缺少通过校验的两个结果文件或合法违规回执，
     * 在当前节点循环内注入修复说明再请模型调用沙箱。次数按检查点里已经持久化的修复说明统计，
     * 挂起恢复后内存计数归零也不丢次数。
     */
    private boolean shouldInterceptBacktestTail(SegmentExecution input) {
        if (backtestLedgerArtifactValidator == null || input.mode() != SegmentMode.TODO) {
            return false;
        }
        JsonNode payload = input.payload();
        if (payload.path("remainingTodosExist").asBoolean(true)) {
            return false;
        }
        AgentRun run = agentRunMapper == null ? null : agentRunMapper.findById(input.identity().runId());
        boolean backtest = payload.path("backtestScene").asBoolean(false)
                || (run != null && BacktestSceneSupport.isPortfolioRuleBacktest(run.getExt(), objectMapper));
        if (!backtest || run == null) {
            return false;
        }
        return !backtestLedgerArtifactValidator.validate(run).complete();
    }

    private static int countBacktestTailRepairs(List<PromptMessage> messages) {
        int count = 0;
        if (messages == null) {
            return 0;
        }
        for (PromptMessage message : messages) {
            if (message == null || !(message.message() instanceof UserMessage userMessage)) {
                continue;
            }
            String text = userMessageText(userMessage);
            if (text.contains("规则分仓回测还没有通过记账辅助库写出校验产物")) {
                count++;
            }
        }
        return count;
    }

    private static String userMessageText(UserMessage userMessage) {
        try {
            String text = userMessage.singleText();
            return text == null ? "" : text;
        } catch (RuntimeException ignored) {
            return userMessage.toString();
        }
    }

    /**
     * 一个模型回合的工具批结果：要么立即返回，要么带着新检查点继续下一回合。
     *
     * @param pythonJobStarted 本批是否真的向沙箱提交了新的 executePython 作业；修复回合用它判定后置条件
     */
    /**
     * 把失败指纹集合装进当前线程的上下文，供工具侧在容量准入前拦住原样重放。
     *
     * <p>集合为空时不装：没有失败行就没什么可拦，反复设置只会给线程上下文留下无意义的对象。
     * 修复回合同时写入当前修复次数；非修复回合只装指纹。</p>
     */
    private static void activateRepairContext(PythonRepairContext context, Integer attempt) {
        AgentContext.clearPythonRepairContext();
        AgentContext.clearPythonRefineAttempt();
        if (context == null) {
            return;
        }
        if (attempt != null) {
            AgentContext.setPythonRefineAttempt(attempt);
        }
        if (!context.failedRequestFingerprints().isEmpty()) {
            AgentContext.setPythonRepairContext(context);
        }
    }

    private record BatchResult(Outcome outcome, NodeSegmentCheckpoint checkpoint, boolean pythonJobStarted) {
        static BatchResult resumeLater(Outcome outcome) {
            return new BatchResult(outcome, null, false);
        }

        static BatchResult resumeLater(Outcome outcome, boolean pythonJobStarted) {
            return new BatchResult(outcome, null, pythonJobStarted);
        }

        static BatchResult nextTurn(NodeSegmentCheckpoint checkpoint) {
            return new BatchResult(null, checkpoint, false);
        }
    }

    /**
     * 处理一个模型回合里的工具批。
     *
     * <p>普通工具当场执行，结果按模型回复里的原始顺序写回消息列表；只有异步作业才写等待组成员、
     * 结束当前分段。混合批先执行完普通工具再挂起异步作业，恢复时只接回异步成员，普通工具的结果
     * 已经随分段检查点保存，配对关系不丢。</p>
     */
    private BatchResult executeToolBatch(SegmentExecution input,
                                         NodeSegmentCheckpoint checkpoint,
                                         List<PromptMessage> messages,
                                         AiMessage reply,
                                         List<ToolExecutionRequest> calls) {
        List<WaitMemberDraft> drafts = new ArrayList<>();
        for (int index = 0; index < calls.size(); index++) {
            ToolExecutionRequest call = calls.get(index);
            String rawToolCallId = call.id() == null || call.id().isBlank() ? null : call.id();
            if (rawToolCallId == null && toolDispatcher.requiresStableOperationId(call.name())) {
                // 转后台的工具没有稳定身份就没法在进程退出后找回同一个外部作业，
                // 与其存一组没人认得出来的成员，不如让这个节点按失败收场。
                return BatchResult.resumeLater(new Outcome.Completed(failurePatch(input, checkpoint,
                        "wait_group_async_tool_without_call_id:" + call.name(), null)));
            }
            String operationId = rawToolCallId == null ? null
                    : toolDispatcher.stableOperationId(call.name(), rawToolCallId, input.identity()).orElse(null);
            drafts.add(new WaitMemberDraft(index, rawToolCallId, call.name(),
                    AgentToolRegistry.jobKind(call.name()), operationId));
        }
        List<WaitMemberDraft> inlineDrafts = new ArrayList<>();
        List<WaitMemberDraft> asyncDrafts = new ArrayList<>();
        for (WaitMemberDraft draft : drafts) {
            (requiresWaitMember(draft.getToolName()) ? asyncDrafts : inlineDrafts).add(draft);
        }
        int modelTurn = checkpoint.modelTurn();
        RunReleasePolicy releasePolicy = input.request().getReleasePolicy();
        ReleaseBatch releaseBatch = releasePolicy == null
                ? null
                : releasePolicy.beginBatch(releaseMemberFacts(input, modelTurn, drafts, calls));
        String unwaitable = releaseBatch == null ? null : releaseBatch.rejectionReason();
        if (unwaitable != null) {
            return BatchResult.resumeLater(new Outcome.Completed(failurePatch(input, checkpoint, unwaitable, null)));
        }
        // 助手消息先入列：后面每条工具结果（内联结果或恢复时接回的成员结果）都要与它配对。
        messages.add(PromptMessage.runtimeData(withSyntheticCallIds(reply, calls)));
        int nodeToolCalls = checkpoint.toolCallsUsed() + calls.size();
        boolean budgetExhausted = false;
        for (int position = 0; position < inlineDrafts.size(); position++) {
            if (position > 0) {
                // 每两次工具调用之间检查一次取消；收到取消就停止，不写任何结果。
                ensureRunnable(input.request());
            }
            WaitMemberDraft draft = inlineDrafts.get(position);
            ToolExecutionRequest call = calls.get(draft.getMemberSeq());
            try {
                NodeToolDispatcher.DispatchOutcome outcome = toolDispatcher.dispatchInline(
                        new NodeToolDispatcher.InlineDispatchRequest(
                                input.identity().runId(), input.identity(), modelTurn,
                                draft.getMemberSeq(), inlineCallId(call, draft.getMemberSeq()),
                                draft.getToolName(), call.arguments()));
                messages.add(inlineResultMessage(draft, call, outcome));
            } catch (RunBudgetException budget) {
                // 额度用尽：当前与剩余调用都按预算拒绝信封交回模型，让模型基于已经完成的内联结果作答；
                // 已经拿到的那部分结果留在消息列表里，不因为这一次拒绝丢掉。
                messages.add(budgetRejectedMessage(draft, call, budget));
                appendBudgetRejected(inlineDrafts.subList(position + 1, inlineDrafts.size()), calls, messages, budget);
                appendBudgetRejected(asyncDrafts, calls, messages, budget);
                budgetExhausted = true;
                break;
            }
        }
        if (budgetExhausted) {
            // 不再挂起等待组：下一回合由模型汇总已经完成的部分。模型调用额度也耗尽时，
            // 下一回合的 chatOnce 会抛 RunBudgetException，按原有预算失败路径收场。
            return BatchResult.nextTurn(NodeSegmentCheckpoint.withPromptMessages(
                    checkpoint.modelTurn() + 1, null, messages, nodeToolCalls));
        }
        if (!asyncDrafts.isEmpty()) {
            return suspendForToolCalls(input, checkpoint, messages, asyncDrafts,
                    calls, nodeToolCalls, releaseBatch);
        }
        // 只有普通工具：不写等待组、不切换分段，带着这一回合的结果继续问模型。
        return BatchResult.nextTurn(NodeSegmentCheckpoint.withPromptMessages(
                checkpoint.modelTurn() + 1, null, messages, nodeToolCalls));
    }

    /**
     * 这一次调用是否必须写等待成员并挂起分段。
     *
     * <p>异步作业（沙箱长工具、等待子运行）需要。子运行创建从子运行内联改造起在父节点的模型回合事务里
     * 直接完成，登记为内联工具，不再写成员行。其余工具都在当前分段当场执行。</p>
     */
    private static boolean requiresWaitMember(String toolName) {
        // 挂起与否只看工具声明处的执行方式：子运行内联改造把 spawnSubAgent 的声明改回内联时，
        // 这里不需要跟着改，也不会因为漏改而留下第二条按工具名的判断。
        return AgentToolRegistry.executionMode(toolName) == AgentToolRegistry.ExecutionMode.ASYNC_JOB;
    }

    /**
     * 续租当前分段的领取。返回 false 表示这一段已经不在本 Worker 手里，调用方必须放弃写回。
     *
     * <p>测试与不接工作项存储的调用点不续租，保持原有行为。</p>
     */
    private boolean renewClaimLease(SegmentExecution input) {
        if (workItemStore == null) {
            return true;
        }
        NodeWorkItemMutationResult result;
        try {
            result = workItemStore.renewLease(
                    input.identity(), input.versions().claimEpoch(), input.claimant(), claimLease);
        } catch (RuntimeException unavailable) {
            // 续租写不进库时同样不能继续：此刻无法确认这一段还归本 Worker，先放弃写回，
            // 让租约到期后由调度重新派发，比带着不确定的归属继续执行安全。
            log.warn("分段领取续租失败，本 Worker 放弃这一段的结果：segment={} reason={}",
                    input.identity().describe(), unavailable.getMessage());
            return false;
        }
        if (result != null && result.applied()) {
            return true;
        }
        log.warn("分段领取续租被拒，本 Worker 放弃这一段的结果：segment={} rejection={}",
                input.identity().describe(), result == null ? null : result.rejection());
        return false;
    }

    /** 把一次当场返回的工具结果写成与助手消息配对的结果消息；工具结果一律按运行数据发送。 */
    private PromptMessage inlineResultMessage(WaitMemberDraft draft,
                                              ToolExecutionRequest call,
                                              NodeToolDispatcher.DispatchOutcome outcome) {
        String callId = inlineCallId(call, draft.getMemberSeq());
        if (outcome instanceof NodeToolDispatcher.DispatchOutcome.Completed completed) {
            String output = completed.output() == null ? "" : completed.output();
            if (WaitMemberResultPayload.tooLarge(output, maxMemberResultChars)) {
                String detail = "结果正文 " + output.length() + " 字符，超过上限 "
                        + maxMemberResultChars + "，没有保存";
                return PromptMessage.runtimeData(ToolExecutionResultMessage.from(
                        callId, draft.getToolName(), detail));
            }
            return PromptMessage.runtimeData(ToolExecutionResultMessage.from(
                    callId, draft.getToolName(), output));
        }
        NodeToolDispatcher.DispatchOutcome.Failed failed =
                (NodeToolDispatcher.DispatchOutcome.Failed) outcome;
        String reason = failed.reason() == null ? "" : failed.reason();
        return PromptMessage.runtimeData(ToolExecutionResultMessage.from(
                callId, draft.getToolName(), reason));
    }

    /** 一次内联调用的消息配对名：模型给了身份就用它，没给就按原始序号补一个。 */
    private static String inlineCallId(ToolExecutionRequest call, int callIndex) {
        return call.id() == null || call.id().isBlank()
                ? SYNTHETIC_CALL_ID_PREFIX + callIndex : call.id();
    }

    /** 预算拒绝写成一条工具结果，与恢复路径渲染的是同一份结构化信封。 */
    private PromptMessage budgetRejectedMessage(WaitMemberDraft draft,
                                                ToolExecutionRequest call,
                                                RunBudgetException budget) {
        return PromptMessage.runtimeData(ToolExecutionResultMessage.from(
                inlineCallId(call, draft.getMemberSeq()), draft.getToolName(), budgetRejection(budget)));
    }

    private void appendBudgetRejected(List<WaitMemberDraft> drafts,
                                      List<ToolExecutionRequest> calls,
                                      List<PromptMessage> messages,
                                      RunBudgetException budget) {
        if (drafts.isEmpty()) {
            return;
        }
        String rejection = budgetRejection(budget);
        for (WaitMemberDraft draft : drafts) {
            ToolExecutionRequest call = calls.get(draft.getMemberSeq());
            messages.add(PromptMessage.runtimeData(ToolExecutionResultMessage.from(
                    inlineCallId(call, draft.getMemberSeq()), draft.getToolName(), rejection)));
        }
    }

    private String budgetRejection(RunBudgetException budget) {
        return ToolBudgetPromptRenderer.rejection(promptTexts, budget.getDimension(),
                budget.getActual(), budget.getLimit(), objectMapper);
    }

    // ==================== 一次模型回合 ====================

    private List<PromptMessage> initialMessages(SegmentExecution input) {
        List<ToolSpecification> visible = visibleToolSpecifications(input.identity().runId(),
                input.request().getToolSpecifications());
        if (input.mode() == SegmentMode.DIRECT) {
            return List.of(PromptMessage.system(promptService.reactSystemPromptText()),
                    PromptMessage.user(LangchainTodoUserMessageBuilder.buildDirectUserPrompt(
                            promptService, input.request().getUserGoal(),
                            input.request().getDialogueContextPrompt(), visible,
                            ToolCapabilityPromptRenderer.renderText(promptService, visible))));
        }
        return List.of(PromptMessage.system(promptService.reactSystemPromptText()),
                PromptMessage.user(LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                        promptService, input.request().getUserGoal(),
                        input.request().getDialogueContextPrompt(),
                        input.completedTodos(),
                        input.datasetRefs(), input.todo().getDescription(), visible,
                        ToolCapabilityPromptRenderer.renderText(promptService, visible))));
    }

    private AiMessage chatOnce(SegmentExecution input, List<PromptMessage> messages,
                               int modelTurn, int maxMembers) {
        if (promptTexts == null || toolPrompts == null) {
            throw sourceMissing("节点正文准备组件未配置");
        }
        // 已用和剩余每次都会变。附在已经堆叠的正文末尾并留下，下一次请求才能沿用前面的工具结果。
        appendCurrentToolBudget(messages, input.identity().runId());
        List<PromptMessage> actualMessages = new ArrayList<>(messages);
        PromptText admission = renderPolicy("nodeToolAdmissionInstruction", Map.of("maxMembers", String.valueOf(maxMembers)));
        actualMessages.add(Math.min(1, actualMessages.size()), PromptMessage.system(admission));
        if (input.mode() != SegmentMode.DIRECT) {
            PromptText dependencyFacts = LangchainTodoUserMessageBuilder.dependencyCheckFacts(
                    input.request().getDependencyCheck(), input.request().getPlanGeneration(), input.todo().getId());
            actualMessages.add(Math.min(2, actualMessages.size()),
                    PromptMessage.runtimeData(UserMessage.from(dependencyFacts.text())));
        }
        NodeWorkItemIdentity identity = input.identity();
        if (rootTreeCallBudget != null) rootTreeCallBudget.beforeModelCall(identity, Integer.toString(modelTurn));
        String pendingHint = AgentContext.getLastMileHint();
        if (pendingHint != null && !pendingHint.isBlank()) {
            PromptText hint = AgentContext.getLastMileHintPrompt();
            if (hint == null || !pendingHint.equals(hint.text())) throw sourceMissing("预算建议缺少原指令来源");
            actualMessages.add(PromptMessage.user(hint));
            AgentContext.clearLastMileHint();
        }
        var tools = toolPrompts.prepare(visibleToolSpecifications(identity.runId(), input.request().getToolSpecifications()));
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(actualMessages.stream().map(PromptMessage::message).toList())
                .toolSpecifications(tools.specifications()).build();
        ChatModel model = stageModelExtension.bindCall(input.request().executionModelOrDefault(),
                () -> ModelCallIdentity.nodeSegment(identity.runId(), identity.planGeneration(),
                        identity.nodeId(), identity.nodeAttempt(), identity.segmentSequence(), modelTurn));
        var parentSpec = AgentContext.getStructuredOutputSpec();
        AgentContext.clearStructuredOutputSpec();
        ChatResponse response;
        try {
            response = model.chat(chatRequest);
        } finally {
            if (parentSpec == null) AgentContext.clearStructuredOutputSpec();
            else AgentContext.setStructuredOutputSpec(parentSpec);
        }
        AiMessage reply = response == null ? null : response.aiMessage();
        if (reply == null) {
            throw new IllegalStateException("模型没有返回回复，无法继续这个节点：" + identity.describe());
        }
        return reply;
    }

    private PromptText renderPolicy(String fragment, Map<String, String> values) {
        if (promptTexts == null) throw sourceMissing("节点正文读取组件未配置");
        var body = promptTexts.read(promptTexts.current(), Map.of(fragment, fragment)).get(fragment);
        return promptTexts.render(body, values, Map.of());
    }

    private static ModelSendBlockedException sourceMissing(String reason) {
        return new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, reason);
    }

    /**
     * 根树工具调用预算现状的注入文本（每模型回合一次快照读）。
     *
     * <p>只调统一状态方法 {@link RootTreeCallBudget#toolCallBudgetStatus(String)} 传当前运行编号，
     * 计数源（V2 根树共享 / V1 本运行观测统计）由该方法按运行冻结的调度版本自选，本注入点不自选。
     * 额度快照仅用于模型可见性，能否派发仍由既有准入决定。读不到额度（无预算组件或快照为空，
     * 如旧测试桩）时返回空串，调用方不写额度消息。有文字时由 {@link #appendCurrentToolBudget}
     * 接到本回合已堆叠正文的末尾。</p>
     */
    private PromptText toolCallBudgetNote(String runId) {
        return rootTreeCallBudget == null ? PromptText.runtimeData("")
                : ToolBudgetPromptRenderer.render(promptTexts, rootTreeCallBudget.toolCallBudgetStatus(runId));
    }

    /** 把当前剩余额度写成一条用户消息，留在这次请求和之后的上下文末尾。空额度不写。 */
    private void appendCurrentToolBudget(List<PromptMessage> messages, String runId) {
        PromptText budget = toolCallBudgetNote(runId);
        if (budget == null || budget.text() == null || budget.text().isBlank()) return;
        messages.add(PromptMessage.user(budget));
    }

    /** 给每个被拒绝的原调用配一个结果，保留完整对话配对关系，不派发任何工具。 */
    private void appendAdmissionRefusals(List<PromptMessage> messages, AiMessage reply,
                                         List<ToolExecutionRequest> calls, int maxMembers) {
        messages.add(PromptMessage.runtimeData(withSyntheticCallIds(reply, calls)));
        PromptText refusal = renderPolicy("nodeToolAdmissionRefusal",
                Map.of("requested", String.valueOf(calls.size()), "maxMembers", String.valueOf(maxMembers)));
        String output = json(Map.of("ok", false, "error", Map.of(
                "code", "WAIT_GROUP_MEMBER_LIMIT_EXCEEDED", "retryable", true,
                "requested", calls.size(), "maxToolCallsPerTurn", maxMembers,
                "message", refusal.text())));
        for (int index = 0; index < calls.size(); index++) {
            ToolExecutionRequest call = calls.get(index);
            String callId = call.id() == null || call.id().isBlank()
                    ? SYNTHETIC_CALL_ID_PREFIX + index : call.id();
            messages.add(PromptMessage.runtimeData(ToolExecutionResultMessage.from(callId, call.name(), output)));
        }
    }

    /**
     * 交给模型的工具目录。
     *
     * <p>父 Run 只有在持久子代理桥接确认开关和身份均允许时才看见入口；子 Run 不得再生子 Run。
     * 派发层独立复核，防止伪造的模型请求绕过目录。</p>
     */
    private List<ToolSpecification> visibleToolSpecifications(String runId,
                                                              List<ToolSpecification> specifications) {
        if (specifications == null || specifications.isEmpty()) {
            return List.of();
        }
        PersistentSubAgentToolBridge bridge = subAgentBridge == null ? null : subAgentBridge.getIfAvailable();
        List<ToolSpecification> visible = specifications;
        if (bridge == null || !bridge.availableForRun(runId)) {
            visible = specifications.stream()
                    .filter(specification -> !SUB_AGENT_TOOL_NAMES.contains(specification.name()))
                    .toList();
        }
        String extJson = null;
        if (agentRunMapper != null && runId != null && !runId.isBlank()) {
            world.willfrog.agent.platform.entity.AgentRun run = agentRunMapper.findById(runId);
            extJson = run == null ? null : run.getExt();
        }
        return world.willfrog.agentlangchain.tools.AllowedToolsVisibility.apply(visible, extJson, objectMapper);
    }

    private static List<ToolExecutionRequest> toolRequests(AiMessage reply) {
        List<ToolExecutionRequest> requests = reply.toolExecutionRequests();
        return requests == null ? List.of() : requests;
    }

    // ==================== 接回上一次的成员结果 ====================

    private void appendMemberResults(List<PromptMessage> messages, SegmentExecution input, int groupTurn) {
        WaitGroupIdentity groupIdentity = new WaitGroupIdentity(
                previousSegmentIdentity(input.identity()), groupTurn);
        WaitGroup group = waitGroupStore.findGroup(groupIdentity)
                .orElseThrow(() -> new IllegalStateException(
                        "恢复分段找不到等待组：" + input.identity().describe() + " turn=" + groupTurn));
        List<WaitMember> members = waitGroupStore.listMembers(group.getId());
        if (members.isEmpty()) {
            throw new IllegalStateException("等待组里没有成员：" + group.getId());
        }
        ModelSendBlockedException sendBlocked = null;
        for (WaitMember member : members) {
            if (!member.terminal()) {
                throw new IllegalStateException("等待组还没齐备，这一段不该被领取：group=" + group.getId()
                        + " member=" + member.getMemberIdentity() + " state=" + member.getState());
            }
            ModelSendBlockedException blocked = blockedMemberResult(member.getResultRefJson());
            if (blocked != null) {
                // 整组成员结束后才完成等待；执行中的成员继续由等待组管理。
                if (sendBlocked == null) {
                    sendBlocked = blocked;
                }
                continue;
            }
            messages.add(memberResultMessage(member));
        }
        if (sendBlocked != null) {
            // 恢复时沿用派发阶段保存的阻止原因，直接结束节点。
            throw sendBlocked;
        }
    }

    /** 成员结果一律按运行数据交回模型；旧载荷里的来源属性不再读取。 */
    private PromptMessage memberResultMessage(WaitMember member) {
        var message = ToolExecutionResultMessage.from(messageToolCallId(member), member.getToolName(),
                WaitMemberResultPayload.modelText(member.getResultRefJson(), objectMapper));
        return PromptMessage.runtimeData(message);
    }

    private ModelSendBlockedException blockedMemberResult(String resultRefJson) {
        String code = WaitMemberResultPayload.errorCode(resultRefJson, objectMapper);
        if (!ModelSendBlocks.isBlockedCode(code)) {
            return null;
        }
        try {
            JsonNode result = objectMapper.readTree(resultRefJson);
            Map<String, String> locator = new LinkedHashMap<>();
            JsonNode savedLocator = result.path("model_send_block_racing_locator");
            if (savedLocator.isObject()) {
                savedLocator.fields().forEachRemaining(field -> {
                    if (field.getValue().isTextual()) locator.put(field.getKey(), field.getValue().textValue());
                });
            }
            RacingFailure failure = new RacingFailure(result.path("model_send_block_racing_code").asText(""),
                    result.path("model_send_block_racing_reason_code").asText(""), locator);
            return new ModelSendBlockedException(code, result.path("errorDetail").asText(""), failure);
        } catch (Exception exception) {
            throw new IllegalStateException("等待成员的发送阻止原因无法读取", exception);
        }
    }

    private static NodeWorkItemIdentity previousSegmentIdentity(NodeWorkItemIdentity identity) {
        if (identity.segmentSequence() <= 0) {
            throw new IllegalStateException("第零段没有上一段，不该要求接回等待组：" + identity.describe());
        }
        return new NodeWorkItemIdentity(identity.runId(), identity.planGeneration(), identity.nodeId(),
                identity.nodeAttempt(), identity.segmentSequence() - 1);
    }

    /** 工具结果消息与助手消息配对用的名字：模型给了身份就用它，没给就按原始序号补一个。 */
    static String messageToolCallId(WaitMember member) {
        String toolCallId = member.getToolCallId();
        if (toolCallId != null && !toolCallId.isBlank()) {
            return toolCallId;
        }
        return SYNTHETIC_CALL_ID_PREFIX + member.getMemberSeq();
    }

    // ==================== 整组落库与派发 ====================

    /**
     * 把异步作业写成等待组成员并挂起当前分段。
     *
     * <p>调用方已经把助手消息与普通工具的结果放进 {@code messages}，这里只负责异步成员的落库、
     * 派发和下一段检查点；下一段恢复时只接回这些成员。</p>
     */
    private BatchResult suspendForToolCalls(SegmentExecution input,
                                        NodeSegmentCheckpoint checkpoint,
                                        List<PromptMessage> messages,
                                        List<WaitMemberDraft> drafts,
                                        List<ToolExecutionRequest> calls,
                                        int nodeToolCalls,
                                        ReleaseBatch releaseBatch) {
        int modelTurn = checkpoint.modelTurn();
        int nextSegmentSequence = input.identity().segmentSequence() + 1;
        List<PromptMessage> history = new ArrayList<>(messages);

        NodeSegmentCheckpoint nextCheckpoint = NodeSegmentCheckpoint.withPromptMessages(
                checkpoint.modelTurn() + 1, checkpoint.modelTurn(), history, nodeToolCalls);
        String suspensionPayloadJson = json(Map.of(WaitGroupSuspensionMarker.FIELD,
                new WaitGroupSuspensionMarker(checkpoint.modelTurn(), nextSegmentSequence, drafts.size())
                        .toJson(objectMapper)));
        String nextSegmentPayloadJson = json(nextSegmentPayload(input, nextCheckpoint));

        WaitSuspensionRequest suspension = new WaitSuspensionRequest(
                input.identity(),
                input.versions(),
                input.claimant(),
                checkpoint.modelTurn(),
                SchedulerVersion.DUAL_POOL_V2,
                drafts,
                suspensionPayloadJson,
                nextSegmentPayloadJson);
        SuspensionReservation reservation = suspendAndReserveSubAgents(input, calls, suspension);
        if (!reservation.suspended().suspended()) {
            return BatchResult.resumeLater(
                    new Outcome.NotOwned("segment_not_matched:" + input.identity().describe()));
        }
        long groupId = reservation.suspended().groupId();
        if (releaseBatch != null) {
            releaseBatch.attachGroup(groupId);
        }
        DispatchedMembers dispatched = dispatchMembers(groupId, input, modelTurn, releaseBatch, calls);
        Long notificationId = keepNotification(reservation.notificationId(), dispatched.notificationId());
        if (notificationId != null) {
            boolean published = resumedSegmentPublisher.publish(notificationId,
                    input.versions().runControlVersion(),
                    new NodeWorkItemIdentity(input.identity().runId(), input.identity().planGeneration(),
                            input.identity().nodeId(), input.identity().nodeAttempt(), nextSegmentSequence));
            if (!published) {
                log.warn("整组已经齐备但没有立刻放行下一段，留给周期补扫处理：groupId={} segment={}",
                        groupId, input.identity().describe());
            }
        }
        return BatchResult.resumeLater(new Outcome.Suspended(
                groupId, checkpoint.modelTurn(), nextSegmentSequence, drafts.size()),
                dispatched.pythonJobStarted());
    }

    private record SuspensionReservation(WaitSuspensionResult suspended, Long notificationId) {
    }

    /**
     * 一次派发的收尾结果。
     *
     * @param notificationId   刚好让整组齐备的那条恢复通知编号；没有则为空
     * @param pythonJobStarted 本批是否真的向沙箱提交了新的 executePython 作业
     */
    private record DispatchedMembers(Long notificationId, boolean pythonJobStarted) {
    }

    /** 创建意图、等待请求与父节点挂起在同一事务中落库，进程退出后不会只留下其中一半。 */
    private SuspensionReservation suspendAndReserveSubAgents(SegmentExecution input,
                                                              List<ToolExecutionRequest> calls,
                                                              WaitSuspensionRequest suspension) {
        boolean hasSubAgentCall = calls.stream().anyMatch(call -> SUB_AGENT_TOOL_NAMES.contains(call.name()));
        PersistentSubAgentToolBridge bridge = subAgentBridge == null ? null : subAgentBridge.getIfAvailable();
        if (!hasSubAgentCall || bridge == null || !bridge.availableForRun(input.identity().runId())) {
            return new SuspensionReservation(waitGroupStore.suspendSegment(suspension), null);
        }
        if (transactionManager == null) {
            throw new IllegalStateException("子代理创建需要数据库事务，不能只挂起父等待组");
        }
        SuspensionReservation result = new TransactionTemplate(transactionManager).execute(status -> {
            WaitSuspensionResult suspended = waitGroupStore.suspendSegment(suspension);
            if (!suspended.suspended()) {
                return new SuspensionReservation(suspended, null);
            }
            Long notificationId = null;
            for (WaitMember member : waitGroupStore.listMembers(suspended.groupId())) {
                if (member.terminal() || !SUB_AGENT_TOOL_NAMES.contains(member.getToolName())) {
                    continue;
                }
                ToolExecutionRequest call = locateCall(member, calls);
                if (call == null) {
                    throw new IllegalStateException("已挂起的子代理成员找不到原始工具请求："
                            + member.getMemberIdentity());
                }
                if (member.getExternalOperationId() == null || member.getExternalOperationId().isBlank()) {
                    throw new IllegalStateException("子代理成员缺少持久操作身份：" + member.getMemberIdentity());
                }
                try {
                    if (rootTreeCallBudget != null) {
                        // 创建意图会在提交后由 outbox 真正建子 Run；额度必须先于意图在同一事务确认。
                        rootTreeCallBudget.beforeToolCall(input.identity().runId(),
                                suspended.groupId(), member.getMemberIdentity());
                    }
                } catch (RunBudgetException budget) {
                    // 预留额度被拒：工具与子运行都没有执行，与派发路径同款的结构化拒绝载荷
                    // （dimension/used/limit 从捕获处透传），恢复时渲染成拒绝信封而非「工具调用失败」。
                    String resultJson = WaitMemberResultPayload.encode(objectMapper, member.getToolName(),
                            member.getToolCallId(), false, ToolBudgetPromptRenderer.rejection(promptTexts,
                                    budget.getDimension(), budget.getActual(), budget.getLimit(), objectMapper),
                            budgetFailure("run_budget_exceeded", budget),
                            maxMemberResultChars);
                    MemberCompletionResult completed = waitGroupStore.completeMember(new MemberCompletionRequest(
                            suspended.groupId(), member.getMemberIdentity(), WaitMemberState.FAILED,
                            resultJson, member.getExternalOperationId(), input.identity().planGeneration(),
                            input.versions().contextVersion(), input.versions().runControlVersion()));
                    publishMemberCompletion(input, member, completed);
                    notificationId = keepNotification(notificationId, completed.notificationId());
                    continue;
                }
                PersistentSubAgentToolBridge.ReservationRequest request =
                        new PersistentSubAgentToolBridge.ReservationRequest(
                                input.identity().runId(), input.identity(), input.versions(),
                                suspended.groupId(), member.getMemberSeq(), member.getMemberIdentity(),
                                member.getToolCallId(), member.getExternalOperationId(), call.arguments());
                // 创建工具按内联方式执行，不会成为等待成员。历史数据里若出现创建成员，
                // 按无效请求收尾，不再写新的创建意图或投递记录。
                PersistentSubAgentToolBridge.ReservationOutcome outcome =
                        "spawnSubAgent".equals(member.getToolName())
                                ? PersistentSubAgentToolBridge.ReservationOutcome.INVALID_REQUEST
                                : bridge.reserveWait(request);
                if (outcome == null) {
                    throw new IllegalStateException("子代理预留没有返回结果：" + member.getMemberIdentity());
                }
                if (outcome != PersistentSubAgentToolBridge.ReservationOutcome.RESERVED) {
                    String errorCode = switch (outcome) {
                        case LIMIT_EXCEEDED -> "sub_agent_limit_exceeded";
                        case INVALID_REQUEST -> "sub_agent_invalid_request";
                        case NOT_FOUND -> "sub_agent_not_found";
                        case RESERVED -> throw new IllegalStateException("已预留不能写失败结果");
                    };
                    String resultJson = WaitMemberResultPayload.encode(objectMapper, member.getToolName(),
                            member.getToolCallId(), false, "", Map.of("errorCode", errorCode),
                            maxMemberResultChars);
                    MemberCompletionResult completed = waitGroupStore.completeMember(new MemberCompletionRequest(
                            suspended.groupId(), member.getMemberIdentity(), WaitMemberState.FAILED,
                            resultJson, member.getExternalOperationId(), input.identity().planGeneration(),
                            input.versions().contextVersion(), input.versions().runControlVersion()));
                    publishMemberCompletion(input, member, completed);
                    notificationId = keepNotification(notificationId, completed.notificationId());
                }
            }
            return new SuspensionReservation(suspended, notificationId);
        });
        if (result == null) {
            throw new IllegalStateException("子代理挂起事务没有返回结果");
        }
        return result;
    }

    /**
     * 这一批草稿在放行策略眼里的样子。
     *
     * <p>等待组一级的身份来自分段身份与这一段的模型回合，成员一级的身份来自草稿的组内序号、模型给的
     * 工具调用编号，以及派发时的外部作业身份与工具名。参数正文给按参数正文点名的规则用，结果接收方
     * 没有这份正文，按派发时已经记下的命中找回。{@code waitsInBackground} 由工具名决定：会转后台的
     * 工具结果以后才回来，压住与等兄弟成员都有可等的东西。</p>
     */
    private static List<ReleaseMemberFacts> releaseMemberFacts(SegmentExecution input,
                                                               int modelTurn,
                                                               List<WaitMemberDraft> drafts,
                                                               List<ToolExecutionRequest> calls) {
        NodeWorkItemIdentity identity = input.identity();
        List<ReleaseMemberFacts> facts = new ArrayList<>();
        for (int index = 0; index < drafts.size(); index++) {
            WaitMemberDraft draft = drafts.get(index);
            String argumentText = index < calls.size() ? calls.get(index).arguments() : null;
            facts.add(new ReleaseMemberFacts(0L, null,
                    identity.planGeneration(), identity.nodeId(), identity.nodeAttempt(),
                    identity.segmentSequence(), modelTurn, draft.getMemberSeq(), draft.getToolCallId(),
                    draft.getExternalOperationId(), draft.getToolName(), argumentText,
                    WaitMemberState.PENDING.name(), false, requiresWaitMember(draft.getToolName())));
        }
        return List.copyOf(facts);
    }

    /** 一条已落库的成员在放行策略眼里的样子：派发与收尾两处都用它，免得两边凑的字段不一样。 */
    private static ReleaseMemberFacts releaseMemberFacts(SegmentExecution input,
                                                         int modelTurn,
                                                         WaitMember member,
                                                         String argumentText) {
        NodeWorkItemIdentity identity = input.identity();
        return new ReleaseMemberFacts(member.getGroupId(), member.getMemberIdentity(),
                identity.planGeneration(), identity.nodeId(), identity.nodeAttempt(),
                identity.segmentSequence(), modelTurn, member.getMemberSeq(), member.getToolCallId(),
                member.getExternalOperationId(), member.getToolName(), argumentText,
                member.stateEnum().name(), member.terminal(), requiresWaitMember(member.getToolName()));
    }

    /**
     * 逐个派发还没有结果的成员。
     *
     * <p>只动还没派发的成员：同一次模型回合被重复执行时，已经落终态或已经在执行中的成员原样保留，
     * 不会第二次调用工具。返回这一次刚好让整组齐备的那条恢复通知编号。</p>
     */
    private DispatchedMembers dispatchMembers(long groupId,
                                              SegmentExecution input,
                                              int modelTurn,
                                              ReleaseBatch releaseBatch,
                                              List<ToolExecutionRequest> calls) {
        List<WaitMember> members = waitGroupStore.listMembers(groupId);
        Long notificationId = null;
        boolean pythonJobStarted = false;
        try {
            for (WaitMember member : members) {
                if (member.terminal() || member.stateEnum() == WaitMemberState.RUNNING) {
                    continue;
                }
                if (awaitingPersistedSandboxDispatch(member)) {
                    // 创建请求已在外部调用前落库。原派发线程可能已经退出；重跑节点不得把它
                    // 当作新调用，也不得将预留请求写成普通工具失败。恢复器会核对旧领取者已退出、
                    // 容量已归还，再按原操作号查询或原样重发。
                    continue;
                }
                ToolExecutionRequest call = locateCall(member, calls);
                if (call == null) {
                    notificationId = keepNotification(notificationId, completeMember(input, modelTurn,
                            releaseBatch, member, false, "",
                            frameworkFailure("wait_group_member_request_missing"), null));
                    continue;
                }
                NodeToolDispatcher.DispatchOutcome outcome = toolDispatcher.dispatch(
                        new NodeToolDispatcher.DispatchRequest(
                                input.identity().runId(), input.identity(), groupId, member.getMemberSeq(),
                                member.getMemberIdentity(), member.getToolCallId(), member.getToolName(),
                                call.arguments()));
                if (outcome instanceof NodeToolDispatcher.DispatchOutcome.Completed completed) {
                    notificationId = keepNotification(notificationId, completeMember(input, modelTurn,
                            releaseBatch, member, true, completed.output(), Map.of(), call.arguments()));
                } else if (outcome instanceof NodeToolDispatcher.DispatchOutcome.Failed failed) {
                    notificationId = keepNotification(notificationId, completeMember(input, modelTurn,
                            releaseBatch, member, false, failed.reason(), Map.of(), call.arguments()));
                } else if (outcome instanceof NodeToolDispatcher.DispatchOutcome.Pending pending) {
                    // 后台作业已经建出来了。成员从「待派发」进入「执行中」，并把派发证明与下次查询
                    // 时间写上：证明留给结果接收方收尾，查询时间让接收方能找到这个成员。
                    boolean marked = waitGroupStore.markMemberDispatched(groupId, member.getMemberIdentity(),
                            pending.operationId(), pending.dispatchProofJson(), firstPollAt(),
                            input.versions().runControlVersion());
                    // 沙箱作业真的提交了才算修复回合满足「重新执行工具」的后置条件；
                    // 即时失败与身份不一致都不会建出作业。
                    pythonJobStarted |= PYTHON_TOOL_NAME.equals(member.getToolName());
                    if (!marked) {
                        log.warn("成员已经在别处派发过，这一次不重复标记：group={} member={} task={}",
                                groupId, member.getMemberIdentity(), pending.taskId());
                    } else {
                        log.info("等待成员已转后台：group={} member={} seq={} {}",
                                groupId, member.getMemberIdentity(), member.getMemberSeq(), pending.taskId());
                    }
                }
            }
        } catch (RunBudgetException budget) {
            // 额度耗尽：还没拿到结果的成员记成失败，让整组仍然能齐备；本段按挂起收场，
            // 下一段恢复后模型调用会再次撞上额度检查，由那一次给出节点失败结果。
            // dimension/actual/limit 在捕获处最全，随成员载荷结构化透传，往后每跳只透传不重算，
            // 恢复时由 WaitMemberResultPayload 渲染成拒绝信封而不是「工具调用失败」。
            notificationId = keepNotification(notificationId,
                    abortRemainingMembers(groupId, input, modelTurn, releaseBatch, members,
                            "run_budget_exceeded", budget));
            log.warn("派发期间额度耗尽，未完成的成员按失败记：groupId={} segment={} dimension={} {}/{}",
                    groupId, input.identity().describe(), budget.getDimension(),
                    budget.getActual(), budget.getLimit());
        } catch (RuntimeException e) {
            ModelSendBlocked blocked = ModelSendBlocks.find(e).orElse(null);
            if (blocked != null) {
                // 挂起后以持久结果为准；阻止原因留给下一分段在模型调用前检查。
                return new DispatchedMembers(keepNotification(notificationId,
                        abortRemainingMembers(groupId, input, modelTurn, releaseBatch, members,
                                modelSendBlockPayload(blocked))), pythonJobStarted);
            }
            if (!LangchainTerminalToolErrorHandler.isTerminalSignal(e)) {
                throw e;
            }
            // 取消、暂停这一类控制信号要求当前 Worker 松开调用栈。先把没拿到结果的成员记成失败，
            // 让等待链停在「组已齐备」而不是永远等不到人；随后原样抛出，交给上层收尾。
            abortRemainingMembers(groupId, input, modelTurn, releaseBatch, members,
                    "member_dispatch_aborted", null);
            throw e;
        }
        return new DispatchedMembers(notificationId, pythonJobStarted);
    }

    private Long abortRemainingMembers(long groupId,
                                       SegmentExecution input,
                                       int modelTurn,
                                       ReleaseBatch releaseBatch,
                                       List<WaitMember> members,
                                       String errorCode,
                                       RunBudgetException budget) {
        Map<String, Object> failure = budget != null
                ? budgetFailure(errorCode, budget)
                : Map.of("errorCode", errorCode);
        return abortRemainingMembers(groupId, input, modelTurn, releaseBatch, members, failure);
    }

    private Long abortRemainingMembers(long groupId,
                                       SegmentExecution input,
                                       int modelTurn,
                                       ReleaseBatch releaseBatch,
                                       List<WaitMember> members,
                                       Map<String, Object> failure) {
        Long notificationId = null;
        for (WaitMember member : members) {
            if (member.terminal() || member.stateEnum() == WaitMemberState.RUNNING
                    || awaitingPersistedSandboxDispatch(member)) {
                continue;
            }
            notificationId = keepNotification(notificationId, completeMember(input, modelTurn,
                    releaseBatch, member, false, "", failure, null));
        }
        return notificationId;
    }

    private static Map<String, Object> frameworkFailure(String errorCode) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("errorCode", errorCode);
        return extra;
    }

    private static Map<String, Object> modelSendBlockPayload(ModelSendBlocked blocked) {
        ModelSendBlocked safe = new ModelSendBlockedException(blocked.code(), blocked.reason(), blocked.racingFailure());
        Map<String, Object> payload = new LinkedHashMap<>(ModelSendBlocks.failureMetadata(safe));
        payload.put("errorCode", safe.code());
        payload.put("errorDetail", safe.reason());
        return payload;
    }

    /** 预算拒绝的成员失败载荷：dimension/used/limit 从捕获处异常透传，恢复时渲染成结构化拒绝信封。 */
    private static Map<String, Object> budgetFailure(String errorCode, RunBudgetException budget) {
        Map<String, Object> failure = new LinkedHashMap<>();
        failure.put("errorCode", errorCode);
        failure.put("errorDetail", "当前运行预算已用尽，无法继续调用工具。");
        failure.put("dimension", budget.getDimension());
        failure.put("used", budget.getActual());
        failure.put("limit", budget.getLimit());
        return failure;
    }

    private static boolean awaitingPersistedSandboxDispatch(WaitMember member) {
        return member.stateEnum() == WaitMemberState.PENDING
                && AgentToolRegistry.jobKind(member.getToolName()) == AsyncToolTaskKind.SANDBOX_TOOL
                && member.getDispatchProofJson() != null;
    }

    private Long keepNotification(Long current, Long candidate) {
        return candidate != null ? candidate : current;
    }

    /** 上报一个成员的终态；返回这一次刚好让整组齐备的那条恢复通知编号，没有就是空。 */
    private Long completeMember(SegmentExecution input,
                                int modelTurn,
                                ReleaseBatch releaseBatch,
                                WaitMember member,
                                boolean success,
                                String output,
                                Map<String, Object> extra,
                                String argumentText) {
        ReleaseMemberFacts facts = releaseMemberFacts(input, modelTurn, member, argumentText);
        ImmediateOutcome outcome = releaseBatch == null
                ? ImmediateOutcome.none()
                : releaseBatch.immediateOutcome(facts);
        if (outcome.designatedFailure()) {
            // 验收预置数据点名这条成员按失败收尾：工具当场真的成功了也记成失败，这正是这个场景要造出来的
            // 「有一条成员失败、其余的照常」。工具的真实输出留在成员行里，失败原因单独写清楚。
            // 这条成员本来就是失败的（额度耗尽、控制信号中止、工具自己报错）时不覆盖真实原因：
            // 覆盖掉会让排查的人以为是预置数据把它弄失败的，预置数据那句另记一处。
            extra = new LinkedHashMap<>(extra);
            if (success) {
                success = false;
                extra.put("errorCode", outcome.designatedFailureCode());
                extra.put("errorDetail", outcome.designatedFailureDetail());
            } else {
                extra.put("designatedFailure", outcome.designatedFailureDetail());
            }
        } else if (outcome.actionNotApplied()) {
            // 压住结果与等兄弟成员先落终态这两种规则，针对的是「结果以后才回来」的成员。这条成员在
            // 本次调用里没有进入等待（当场出结果，或者被额度、控制信号按失败中止），那两条动作没有
            // 可作用的对象。派发之前已经按工具名拦过一次，这里是最后一道：动作没有落到它身上，就不
            // 能在终态核对里算成「压住过」或者「等过」，所以这一条按预置数据自己的错误码收场，并把
            // 「动作没有生效」写进证据。
            extra = new LinkedHashMap<>(extra);
            if (success) {
                success = false;
                extra.put("errorCode", outcome.notAppliedCode());
                extra.put("errorDetail", outcome.notAppliedDetail());
            } else {
                extra.put("ruleActionNotApplied", outcome.notAppliedDetail());
            }
        }
        String resultJson;
        if ("run_budget_exceeded".equals(extra.get("errorCode")) && (output == null || output.isBlank())
                && extra.get("used") instanceof Number used && extra.get("limit") instanceof Number limit) {
            String rejection = ToolBudgetPromptRenderer.rejection(promptTexts,
                    String.valueOf(extra.get("dimension")), used.longValue(), limit.longValue(), objectMapper);
            resultJson = WaitMemberResultPayload.encode(objectMapper, member.getToolName(),
                    member.getToolCallId(), success, rejection, extra, maxMemberResultChars);
        } else {
            resultJson = WaitMemberResultPayload.encode(objectMapper, member.getToolName(),
                    member.getToolCallId(), success, output, extra, maxMemberResultChars);
        }
        MemberCompletionResult result = persistMemberCompletion(new MemberCompletionRequest(
                member.getGroupId(),
                member.getMemberIdentity(),
                // 编码器可能将超长结果改写为失败，成员终态沿用最终载荷的业务判定。
                WaitMemberResultPayload.succeeded(resultJson, objectMapper)
                        ? WaitMemberState.SUCCEEDED : WaitMemberState.FAILED,
                resultJson,
                member.getExternalOperationId(),
                input.identity().planGeneration(),
                input.versions().contextVersion(),
                input.versions().runControlVersion()), member);
        if (!result.applied()) {
            log.info("成员结果没有写进去（重复上报或已落终态）：group={} member={}",
                    member.getGroupId(), member.getMemberIdentity());
            return result.notificationId();
        }
        publishMemberCompletion(input, member, result);
        if (releaseBatch != null) {
            releaseBatch.recordImmediateApplied(facts, outcome);
        }
        return result.notificationId();
    }

    /** 通知只引用最终保存结果；活动事务交给发布器在提交后读取，回滚不发送。 */
    private void publishMemberCompletion(SegmentExecution input, WaitMember member, MemberCompletionResult result) {
        if (!result.applied() || resultEvents == null) return;
        try {
            resultEvents.publishMemberAfterCommit(input.identity().runId(), input.request().getUserId(),
                    member.getGroupId(), member.getMemberIdentity());
        } catch (RuntimeException failure) {
            // 展示通知失败不改变成员终态，也不进入结果载荷降级重写。
            log.warn("成员终态已保存，结果通知未发送：group={} member={}",
                    member.getGroupId(), member.getMemberIdentity(), failure);
        }
    }

    /**
     * 按工具原文写入成员终态。
     *
     * <p>写不进去就向外抛出，由工作项的租约与领取轮次决定下一次重试；不再用短失败载荷
     * 改写一次已经成功的结果，避免把成功改写成失败。</p>
     */
    private MemberCompletionResult persistMemberCompletion(MemberCompletionRequest request, WaitMember member) {
        return waitGroupStore.completeMember(request);
    }

    /** 在这一次模型回合的请求里找回某个成员对应的那条工具请求。 */
    private ToolExecutionRequest locateCall(WaitMember member, List<ToolExecutionRequest> calls) {
        String toolCallId = member.getToolCallId();
        if (toolCallId != null && !toolCallId.isBlank()) {
            for (ToolExecutionRequest call : calls) {
                if (toolCallId.equals(call.id())) {
                    return call;
                }
            }
            return null;
        }
        Integer memberSeq = member.getMemberSeq();
        return memberSeq != null && memberSeq >= 0 && memberSeq < calls.size() ? calls.get(memberSeq) : null;
    }

    /**
     * 模型没有给出工具调用身份时，给助手消息里的这条请求补一个只在本组内使用的名字。
     *
     * <p>补名字只影响消息配对：等待成员的稳定身份仍然按「组 + 原始序号」计算（见
     * {@code WaitMemberIdentity}），不会因为这个占位名字变成一个「有身份的调用」。</p>
     */
    private AiMessage withSyntheticCallIds(AiMessage reply, List<ToolExecutionRequest> calls) {
        boolean synthetic = false;
        for (int index = 0; index < calls.size(); index++) {
            String id = calls.get(index).id();
            if (id == null || id.isBlank()) {
                synthetic = true;
                break;
            }
        }
        if (!synthetic) {
            return reply;
        }
        List<ToolExecutionRequest> rewritten = new ArrayList<>();
        for (int index = 0; index < calls.size(); index++) {
            ToolExecutionRequest call = calls.get(index);
            String id = call.id();
            if (id != null && !id.isBlank()) {
                rewritten.add(call);
            } else {
                rewritten.add(ToolExecutionRequest.builder()
                        .id(SYNTHETIC_CALL_ID_PREFIX + index)
                        .name(call.name())
                        .arguments(call.arguments())
                        .build());
            }
        }
        return AiMessage.builder()
                .text(reply.text())
                .toolExecutionRequests(rewritten)
                .build();
    }

    // ==================== 分段结果与载荷 ====================

    private Map<String, Object> nextSegmentPayload(SegmentExecution input, NodeSegmentCheckpoint checkpoint) {
        Map<String, Object> next = objectMapper.convertValue(input.payload(),
                new TypeReference<Map<String, Object>>() { });
        next.put("kind", input.mode() == SegmentMode.DIRECT ? KIND_DIRECT_LOOP : KIND_TODO);
        // 挂起标记只属于刚结束的那一段，下一段不许带上它，否则协调侧会一直把这一段当成挂起。
        next.remove(WaitGroupSuspensionMarker.FIELD);
        next.put(NodeSegmentCheckpoint.FIELD, checkpoint.toJson(objectMapper));
        return next;
    }

    private Map<String, Object> turnResultPatch(SegmentExecution input,
                                                NodeSegmentCheckpoint checkpoint,
                                                String text) {
        String output = text == null ? "" : text.trim();
        if (input.mode() == SegmentMode.DIRECT) {
            if (output.isEmpty()) {
                return failurePatch(input, checkpoint, "empty_direct_output", null);
            }
            Map<String, Object> patch = basePatch(true, output, output, "", Map.of(), checkpoint, input);
            patch.put("finalAnswer", output);
            return patch;
        }
        if (output.isEmpty()) {
            return failurePatch(input, checkpoint, "empty_todo_output:" + input.todo().getId(), null);
        }
        return basePatch(true, output, output, "", Map.of(), checkpoint, input);
    }

    private Map<String, Object> failurePatch(SegmentExecution input,
                                             NodeSegmentCheckpoint checkpoint,
                                             String reason,
                                             Map<String, Object> failureMetadata) {
        return basePatch(false, "", reason, reason,
                failureMetadata == null ? Map.of() : failureMetadata, checkpoint, input);
    }

    private Map<String, Object> basePatch(boolean success,
                                          String output,
                                          String summary,
                                          String failureReason,
                                          Map<String, Object> failureMetadata,
                                          NodeSegmentCheckpoint checkpoint,
                                          SegmentExecution input) {
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("kind", input.mode() == SegmentMode.DIRECT ? KIND_DIRECT_LOOP : KIND_TODO);
        patch.put("success", success);
        patch.put("output", output);
        patch.put("summary", summary);
        patch.put("failureReason", failureReason);
        patch.put("failureMetadata", failureMetadata);
        // toolCallsUsed 记本节点累计（前面各段加这一段），cumulativeToolCallsUsed 记 Run 级累计。
        // 挂起的那几段只有挂起标记、没有结果，所以按行累加不会重复计数。
        patch.put("toolCallsUsed", checkpoint.toolCallsUsed());
        patch.put("cumulativeToolCallsUsed",
                Math.max(0, input.payload().path("toolCallsUsed").asInt(0)) + checkpoint.toolCallsUsed());
        return patch;
    }

    /**
     * direct 形态每次模型回合前的两个形态专属上限判断。
     *
     * <p>轮数与费用都按根运行（根及其子运行）累计，追问后不重置；读取的是当前热配置快照，
     * 热更新在下一次检查生效。没有注入成本明细或没有触发上限时返回 null。</p>
     */
    private Map<String, Object> directLimitFailure(SegmentExecution input, NodeSegmentCheckpoint checkpoint) {
        if (input.mode() != SegmentMode.DIRECT || agentRunLlmCallCostMapper == null) {
            return null;
        }
        AgentLlmProperties.DirectLoop limits = currentDirectLoopLimits();
        int maxTurns = limits == null || limits.getMaxTurns() == null
                ? DEFAULT_DIRECT_MAX_TURNS : limits.getMaxTurns();
        double maxCostUsd = limits == null || limits.getMaxCostUsd() == null
                ? DEFAULT_DIRECT_MAX_COST_USD : limits.getMaxCostUsd();
        String rootRunId = resolveRootRunId(input.identity().runId());
        if (maxTurns > 0) {
            long usedTurns = agentRunLlmCallCostMapper.countByRunTree(rootRunId);
            if (usedTurns >= maxTurns) {
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("max_turns", maxTurns);
                metadata.put("used_turns", usedTurns);
                recordDirectLoopLimitEvent(input, "max_turns", REASON_MAX_TURNS_EXCEEDED, metadata);
                return failurePatch(input, checkpoint, REASON_MAX_TURNS_EXCEEDED, metadata);
            }
        }
        if (maxCostUsd > 0) {
            AgentRunLlmCallCostTreeAggregate aggregate = agentRunLlmCallCostMapper.sumCostByRunTree(rootRunId);
            BigDecimal costAmount = aggregate == null || aggregate.getCostAmount() == null
                    ? BigDecimal.ZERO : aggregate.getCostAmount();
            if (costAmount.compareTo(BigDecimal.valueOf(maxCostUsd)) >= 0) {
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("cost_usd", costAmount.doubleValue());
                metadata.put("provider_actual_cost", aggregate.getProviderActualCost() == null
                        ? 0.0 : aggregate.getProviderActualCost().doubleValue());
                metadata.put("abnormal_billing_count", aggregate.getAbnormalBillingCount() == null
                        ? 0L : aggregate.getAbnormalBillingCount());
                metadata.put("max_cost_usd", maxCostUsd);
                recordDirectLoopLimitEvent(input, "max_cost_usd", REASON_COST_BUDGET_EXCEEDED, metadata);
                return failurePatch(input, checkpoint, REASON_COST_BUDGET_EXCEEDED, metadata);
            }
        }
        return null;
    }

    private AgentLlmProperties.DirectLoop currentDirectLoopLimits() {
        if (agentLlmConfigLoader == null) {
            return null;
        }
        try {
            return agentLlmConfigLoader.current()
                    .map(AgentLlmProperties::getAgent)
                    .map(AgentLlmProperties.Agent::getDirectLoop)
                    .orElse(null);
        } catch (RuntimeException failure) {
            log.warn("读取 direct 上限热配置失败，按默认值处理: {}", failure.getMessage());
            return null;
        }
    }

    private AgentRun loadRun(String runId) {
        if (agentRunMapper == null || runId == null || runId.isBlank()) {
            return null;
        }
        try {
            return agentRunMapper.findById(runId);
        } catch (RuntimeException failure) {
            log.warn("读取运行信息失败: runId={} reason={}", runId, failure.getMessage());
            return null;
        }
    }

    private String resolveRootRunId(String runId) {
        AgentRun run = loadRun(runId);
        if (run == null || run.getExt() == null || run.getExt().isBlank()) {
            return runId;
        }
        try {
            JsonNode ext = RootFormLock.parseExtNode(objectMapper, run.getExt());
            return RootFormLock.resolveRootRunId(ext, runId);
        } catch (RuntimeException failure) {
            return runId;
        }
    }

    private void recordDirectLoopLimitEvent(SegmentExecution input, String limit, String reason,
                                            Map<String, Object> metadata) {
        if (eventService == null) {
            return;
        }
        String runId = input.identity().runId();
        AgentRun run = loadRun(runId);
        String userId = run == null ? null : run.getUserId();
        if (userId == null || userId.isBlank()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("limit", limit);
        payload.put("reason", reason);
        payload.putAll(metadata);
        try {
            eventService.append(runId, userId, EVENT_DIRECT_LOOP_LIMIT, payload);
        } catch (RuntimeException failure) {
            log.warn("写入 DIRECT_LOOP_LIMIT 事件失败: runId={} reason={}", runId, failure.getMessage());
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("分段载荷无法编码", e);
        }
    }

    private void ensureRunnable(LangchainWorkflowRequest request) {
        if (request == null) {
            return;
        }
        Optional<String> stop = executionGuard.stopReason(request.getRunId(), request.getUserId());
        if (stop.isPresent()) {
            throw new RunInterruptedException(stop.get());
        }
    }
}
