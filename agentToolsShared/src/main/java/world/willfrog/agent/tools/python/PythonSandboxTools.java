package world.willfrog.agent.tools.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.agent.platform.prompt.TerminalResultPromptTexts;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.Tool;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.artifact.PersistentArtifactRegistry;
import world.willfrog.agent.platform.dataanalysis.*;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapterRegistry;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapters;
import world.willfrog.agent.tools.sandboxjob.SandboxJobObservability;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.agent.tools.sandboxjob.SandboxJobWaitPolicy;
import world.willfrog.agent.tools.sandboxjob.SandboxTerminalResultView;
import world.willfrog.agent.tools.sandboxjob.SandboxToolJobLifecycle;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.finance.FinanceRecordChannelConfigLoader;
import world.willfrog.agent.platform.finance.FinanceRecordChannelProcessor;
import world.willfrog.agent.platform.finance.FinanceRecordDecoder;
import world.willfrog.agent.platform.finance.FinanceRecordExtractionRequest;
import world.willfrog.agent.platform.finance.FinanceRecordExtractionResult;
import world.willfrog.agent.platform.finance.FinanceRecordProcessingException;
import world.willfrog.agent.platform.finance.FinanceToolResultFormatter;
import world.willfrog.agent.platform.debug.DebugObservabilityService;
import world.willfrog.agent.platform.service.ToolDescriptionTexts;
import world.willfrog.agent.platform.service.PythonRiskReviewService;
import world.willfrog.agent.platform.wait.WaitGroupMemberExecutionContext;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.tools.finance.FinanceResultModelAdapter;
import world.willfrog.agent.workflow.AgentRunDatasetCsvWriter;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;
import world.willfrog.agent.workflow.DatasetPersistedEvent;
import world.willfrog.agent.tools.datafrog.DataFrogObjectClient;
import world.willfrog.agent.tools.dataset.DatasetEntryMetadataReader;
import world.willfrog.agent.tools.dataset.RunLevelIdResolver;
import world.willfrog.alphafrogmicro.sandbox.idl.*;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;

import com.google.protobuf.util.JsonFormat;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * LangChain4j 工具：在隔离 Python 沙箱中执行代码，并把当前 agent 运行选中的 dataset / manifest 挂载进沙箱。
 * 调用方传入的是 {@code listMyData} 返回的 run 级局部编号，本类负责解析编号、生成路径映射 CSV、
 * 创建沙箱任务并轮询直至成功、失败或超时。
 */
@Component
@Slf4j
public class PythonSandboxTools {

    /** 轮询沙箱任务状态的间隔（毫秒）。 */
    private static final int POLL_INTERVAL_MS = 1000;
    /** lease 剩余一半时续租，避免每次 fast-path poll 都写 PostgreSQL。 */
    private static final long DAG_LEASE_RENEW_AHEAD_MILLIS =
            DagBlockingWorkerLease.LEASE_DURATION.toMillis() / 2L;
    /** schema 2 起保证 estimate 与 reservation 同源；旧错配兼容只能处理 schema 1。 */
    private static final int DATA_INTENSE_ANCHOR_SCHEMA_VERSION = 2;
    /**
     * 数据分析调用的尝试轮次。
     *
     * <p>新旧两条路径都从第一轮开始：同一段里重试换的是工具调用身份（模型给出的调用编号），
     * 身份变了外部作业也就换了，不需要靠轮次区分。</p>
     */
    private static final int DATA_ANALYSIS_ATTEMPT = 1;

    /**
     * 平台数据对象标识前缀（014-data-04）：dataset_ids 里 ds_ 前缀 token 走平台对象分支，
     * 纯数字 token 走原 run 级编号路径；两套标识互不混用。
     */
    private static final String PLATFORM_OBJECT_ID_PREFIX = "ds_";
    /** 平台对象 CSV 副本的持久化登记 TTL（小时）：与 DatasetRegistry 既有口径一致，12h。 */
    private static final long PLATFORM_OBJECT_ARTIFACT_TTL_HOURS = 12L;
    /** 平台对象名做文件名的长度上限（防超长名打爆文件系统）。 */
    private static final int PLATFORM_OBJECT_NAME_MAX_CHARS = 64;

    /**
     * 写给模型的完整说明只维护在 classpath 权威文件里。
     * {@code @Tool} 不再放正文：LangChain4j 反射只要方法签名，目录构建时再覆盖成权威正文。
     * 文件缺失或为空时加载直接失败，不再在 Java 里放第二份说明。
     */
    public static String loadToolDescription() {
        return ToolDescriptionTexts.require("executePython");
    }

    @DubboReference
    private PythonSandboxService pythonSandboxService;

    private final ObjectMapper objectMapper;

    @Autowired
    private ProducerPromptTexts promptTexts;

    @Autowired
    private TerminalResultPromptTexts terminalPromptTexts;

    /**
     * 订阅数据集持久化事件，并在单次 agent 运行内维护「局部编号 → 条目」映射。
     * 标记为可选注入（{@code required=false}），便于单元测试在不启动完整 Spring 上下文时运行。
     */
    @Autowired(required = false)
    private AgentRunDatasetRegistry agentRunDatasetRegistry;

    /**
     * 014-data-04：DataFrog 平台数据对象消费端（可选注入，纯单元测试不接 DataFrog 时为 null；
     * dataset_ids 里出现 ds_ token 且本依赖缺失时按结构化错误失败，不创建沙箱任务）。
     */
    @Autowired(required = false)
    private DataFrogObjectClient dataFrogObjectClient;

    /** 014-data-04：平台对象 CSV 经 DatasetPersistedEvent 登记进当前 run（与取数工具同一入口）。 */
    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;

    /** 014-data-04：平台对象 CSV 目录的持久化登记（TTL 与 Run 删除清理），可选注入。 */
    @Autowired(required = false)
    private PersistentArtifactRegistry persistentArtifactRegistry;

    /**
     * 014-new-03：收割产物落盘与幂等登记的公共实现。三个终态出口共用：
     * 本类的 terminalSideEffect 回调、TerminalFormatContextFactory、
     * ToolJobFinalizer 挂起恢复路径；可选注入，纯单元测试未接 Spring 时为 null。
     */
    @Autowired(required = false)
    private RunOutputArtifactHarvester runOutputArtifactHarvester;

    /**
     * 014-data-04：平台对象 CSV 落盘根。与取数工具 dataset 共用同一存储根
     * （agent.tools.market-data.dataset.database-fetched-path），沙箱 runner 能直接按
     * source_path cp，沙箱服务与 Dubbo 契约零改动。
     */
    @Value("${agent.tools.market-data.dataset.database-fetched-path:/data/database_fetched}")
    private String platformObjectStorageRoot;

    @Autowired
    private AgentRunMapper agentRunMapper;

    @Autowired
    private DeploymentIdentityProvider deploymentIdentityProvider;

    @Value("${AF_LANE_TRAFFIC_SCOPE_ID:}")
    private String processLaneTagValue = "";

    private String processLaneTag() {
        return processLaneTagValue == null || processLaneTagValue.isBlank() ? null : processLaneTagValue;
    }

    @Autowired(required = false)
    private DebugObservabilityService debugObservabilityService;

    @Autowired(required = false)
    private DataAnalysisCapacityService dataAnalysisCapacityService;

    @Autowired(required = false)
    private WaitGroupStore waitGroupStore;

    @Autowired(required = false)
    private DataAnalysisCapacityProperties dataAnalysisCapacityProperties;

    @Autowired(required = false)
    private PythonSandboxDispatchStore pythonSandboxDispatchStore;

    @Autowired
    private PythonRiskReviewService pythonRiskReviewService;

    @Autowired(required = false)
    private ToolJobFaultInjector toolJobFaultInjector;

    @Autowired(required = false)
    private DataAnalysisTerminalRecorder dataAnalysisTerminalRecorder;

    @Autowired(required = false)
    private FinanceRecordChannelConfigLoader financeRecordChannelConfigLoader;

    @Autowired(required = false)
    private FinanceRecordChannelProcessor financeRecordChannelProcessor;

    @Autowired(required = false)
    private FinanceResultModelAdapter financeResultModelAdapter;

    private final FinanceToolResultFormatter financeToolResultFormatter;

    @Value("${agent.tool-job.fast-path-ms:1500}")
    private long fastPathMs = 1500L;

    @Value("${sandbox.runtime-environment-version:python-sandbox-v1}")
    private String runtimeEnvironmentVersion = "python-sandbox-v1";

    /**
     * 生产环境的安全开关，默认 false。容量组件接线不完整时直接拒绝创建，
     * 不允许悄悄降级到不带容量管理的老创建路径（老路径没有名额预留、
     * 没有 operationId，重复请求无法去重）。只允许在明确标注的非生产
     * 测试夹具里打开，绝不能指向生产网关。
     */
    @Value("${sandbox.create.allow-legacy-without-capacity:false}")
    private boolean allowLegacyWithoutCapacity = false;

    /**
     * 014-new-03：收割开关开启时的单文件收割上限（字节）。与下载侧上限同一配置键、
     * 同一默认 10MB（AgentArtifactService.downloadMaxBytes 同源），保证「收割进来的
     * 文件必然下载得动」。字段初始化值对齐 @Value 默认，纯单元测试不接 Spring 时行为一致。
     */
    @Value("${agent.artifact.download.max-bytes:10485760}")
    private long collectArtifactMaxBytes = 10485760L;

    /** 014-new-03 CR B2：max-bytes ≤0 时的「warn 一次」开关，避免每次调用刷日志。 */
    private final java.util.concurrent.atomic.AtomicBoolean collectMaxBytesZeroWarned =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private final DatasetEntryMetadataReader metadataReader;

    public PythonSandboxTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.metadataReader = new DatasetEntryMetadataReader(objectMapper);
        this.financeToolResultFormatter = new FinanceToolResultFormatter(objectMapper);
    }

    @Autowired
    public PythonSandboxTools(ObjectMapper objectMapper, FinanceToolResultFormatter formatter,
                              TerminalResultPromptTexts terminalPromptTexts) {
        this.objectMapper = objectMapper;
        this.metadataReader = new DatasetEntryMetadataReader(objectMapper);
        this.financeToolResultFormatter = formatter;
        this.terminalPromptTexts = terminalPromptTexts;
    }

    // ==================== 适配器装配（生命周期框架的四个出口） ====================

    private volatile SandboxJobObservability observability;
    private volatile SandboxJobAdapters sandboxJobAdapters;

    /** 观测出口惰性组装：optional 注入字段在构造后才就绪，首次使用时定格。 */
    private SandboxJobObservability observability() {
        SandboxJobObservability current = observability;
        if (current == null) {
            current = new SandboxJobObservability(debugObservabilityService);
            observability = current;
        }
        return current;
    }

    /** 适配器束惰性组装：请求/运行器/结果/计量四个出口，框架按工具名协作。 */
    private SandboxJobAdapters sandboxJobAdapters() {
        SandboxJobAdapters current = sandboxJobAdapters;
        if (current == null) {
            synchronized (this) {
                current = sandboxJobAdapters;
                if (current == null) {
                    current = new SandboxJobAdapters(
                            new PythonSandboxJobRequestAdapter(),
                            new PythonSandboxJobRunnerAdapter(pythonSandboxService, observability()),
                            new PythonSandboxJobResultAdapter(financeToolResultFormatter, financeResultModelAdapter, terminalPromptTexts),
                            new PythonSandboxJobMeteringAdapter(objectMapper),
                            (context, terminal) -> {
                                // 014-new-03：等待组成员接回路径（WaitMemberResultReceiver 拉到
                                // 终态结果之后）在这里收割产物；成员身份由持久上下文显式传入。
                                // 收割先于 finance：finance 失败会抛出阻断格式化，产物落袋不受它影响。
                                if (runOutputArtifactHarvester != null) {
                                    runOutputArtifactHarvester.harvest(context.runId(), context.userId(),
                                            (TaskResultResponse) terminal.nativePayload());
                                }
                                return extractFinanceIfPresent(
                                        context.runId(), context.userId(), context.todoId(), context.toolCallId(),
                                        terminal.statusName(), (TaskResultResponse) terminal.nativePayload());
                            });
                    sandboxJobAdapters = current;
                }
            }
        }
        return current;
    }

    private PythonSandboxJobRequestAdapter requestAdapter() {
        return (PythonSandboxJobRequestAdapter) sandboxJobAdapters().request();
    }

    private PythonSandboxJobRunnerAdapter runnerAdapter() {
        return (PythonSandboxJobRunnerAdapter) sandboxJobAdapters().runner();
    }

    private PythonSandboxJobResultAdapter resultAdapter() {
        return (PythonSandboxJobResultAdapter) sandboxJobAdapters().result();
    }

    private PythonSandboxJobMeteringAdapter meteringAdapter() {
        return (PythonSandboxJobMeteringAdapter) sandboxJobAdapters().metering();
    }

    /** Spring 装配完成后把适配器束登记进注册表；不走 Spring 的单元测试注册表保持为空。 */
    @PostConstruct
    void registerSandboxJobAdapters() {
        SandboxJobAdapterRegistry.registerEquivalent(sandboxJobAdapters());
    }

    /** 生命周期框架的共享依赖束：每次调用现组，字段的可空语义与既有 null 检查一致。 */
    private SandboxToolJobLifecycle.LifecycleDeps lifecycleDeps() {
        return new SandboxToolJobLifecycle.LifecycleDeps(
                pythonSandboxDispatchStore, dataAnalysisCapacityService, dataAnalysisTerminalRecorder,
                waitGroupStore, toolJobFaultInjector, observability(), objectMapper,
                POLL_INTERVAL_MS, DAG_LEASE_RENEW_AHEAD_MILLIS, fastPathMs);
    }

    /**
     * finance 记录通道是 executePython 的自有终态副作用；框架在结果格式化前回调这里。
     * 014-new-03：同一回调里先做收割产物落袋（生产同步/DAG 阻塞路径的收割挂钩点），
     * 再处理 finance——收割失败只记 warn 不抛出，finance 的失败语义保持原样；
     * 反过来把收割放 finance 之后，会让 finance 异常连带丢掉本可落袋的产物。
     */
    private SandboxToolJobLifecycle.TerminalSideEffect terminalSideEffect() {
        return (runId, identity, anchor, view) -> {
            if (runOutputArtifactHarvester != null) {
                runOutputArtifactHarvester.harvest(runId, AgentContext.getUserId(),
                        (TaskResultResponse) view.nativePayload());
            }
            return processFinanceResult(
                    runId, identity, anchor, view.statusName(), (TaskResultResponse) view.nativePayload());
        };
    }

    /** 每次工具调用都按当前 Run 的持久快照读取，避免热配置改变旧 Run 的磁盘语义。 */
    boolean pythonWorkspaceEnabledForRun(String runId) {
        // 直接构造本工具的旧单元测试没有 Spring 接线，按历史关闭路径运行。
        if (agentRunMapper == null && deploymentIdentityProvider == null) {
            return false;
        }
        if (agentRunMapper == null || deploymentIdentityProvider == null) {
            throw new IllegalStateException("Python 工作区 Run 归属查询接线不完整");
        }
        DeploymentIdentity identity = deploymentIdentityProvider.current();
        AgentRun run = agentRunMapper.findByIdForDeployment(
                runId, identity.deploymentId(), processLaneTag());
        if (run == null) {
            throw new IllegalStateException("当前部署找不到 Python 调用所属的 Run");
        }
        if (run.getExt() == null || run.getExt().isBlank()) {
            return false;
        }
        try {
            JsonNode ext = objectMapper.readTree(run.getExt());
            if (ext == null || !ext.isObject()) {
                throw new IllegalStateException("Run 的 Python 工作区配置不是 JSON 对象");
            }
            JsonNode enabled = ext.path("python_workspace_enabled");
            if (enabled.isMissingNode()) {
                return false;
            }
            if (!enabled.isBoolean()) {
                throw new IllegalStateException("Run 的 Python 工作区开关快照格式无效");
            }
            return enabled.booleanValue();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Run 的 Python 工作区开关快照无法读取", e);
        }
    }

    /**
     * 014-new-03：读取 Run 创建时冻结进 ext JSON 的 generate_artifacts 开关，决定本次
     * 沙箱任务是否请求收割任务产物。语义对齐查询侧判定（LangchainArtifactFacadeService.
     * generateArtifactsRequested）：缺失 / 非 JSON / 解析失败一律按 false——开关缺失只是
     * 「用户没要产物」，不值得像工作区开关那样 fail-closed 拒绝执行；该 helper 是
     * agentLangchainService 包内方法，工具层用不了，只能自读。
     */
    boolean generateArtifactsEnabledForRun(String runId) {
        // 直接构造本工具的旧单元测试没有 Spring 接线，按关闭路径运行。
        if (runId == null || runId.isBlank() || agentRunMapper == null || deploymentIdentityProvider == null) {
            return false;
        }
        try {
            DeploymentIdentity identity = deploymentIdentityProvider.current();
            AgentRun run = agentRunMapper.findByIdForDeployment(
                    runId, identity.deploymentId(), processLaneTag());
            if (run == null || run.getExt() == null || run.getExt().isBlank()) {
                return false;
            }
            JsonNode ext = objectMapper.readTree(run.getExt());
            if (ext == null || !ext.isObject()) {
                return false;
            }
            return ext.path("generate_artifacts").asBoolean(false);
        } catch (Exception readFailure) {
            ModelSendBlocks.rethrowIfBlocked(readFailure);
            log.warn("读取 Run 的产物开关失败，按未开启处理: runId={} err={}", runId, readFailure.getMessage());
            return false;
        }
    }

    /**
     * LangChain4j 暴露给 LLM 的五参数入口；参数名与权威说明中的字段一一对应。
     * 方法上的 {@code @Tool} 不再带正文，目录构建时会覆盖成权威文件。
     */
    @Tool
    public String executePython(String code, String dataset_ids, String manifest_ids, String libraries, Integer timeout_seconds) {
        return executePythonPrompt(code, dataset_ids, manifest_ids, libraries, timeout_seconds).text();
    }

    /**
     * 四参数重载，供历史 Java 调用方与旧测试使用；内部转调五参数入口，{@code manifest_ids} 传 {@code null}。
     * 五参数入口才是面向 LLM 的 {@code @Tool} 路径：{@code dataset_ids} 与 {@code manifest_ids}
     * 分别在各自编号空间中解析，不会再按旧逻辑串行混查。
     */
    public String executePython(String code, String dataset_ids, String libraries, Integer timeout_seconds) {
        return executePythonPrompt(code, dataset_ids, null, libraries, timeout_seconds).text();
    }

    /**
     * {@code executePython} 的实际执行体，整体分为六个阶段：
     * <ol>
     *   <li>解析并校验 {@code dataset_ids} / {@code manifest_ids} 入参</li>
     *   <li>借助 {@link AgentRunDatasetRegistry} 把 run 级局部编号解析为持久化条目</li>
     *   <li>根据已选 manifest 补全其成员 dataset（避免 paths CSV 只有表头）</li>
     *   <li>生成路径映射 CSV，并汇总待挂载的 {@code originalId} 列表</li>
     *   <li>组装 {@link ExecuteRequest}，经 Dubbo 创建沙箱任务</li>
     *   <li>轮询任务状态，直至成功、失败、取消、不存在或超时</li>
     * </ol>
     * 返回值始终是 JSON 字符串：{@code ok=true} 时 {@code data} 含 stdout/stderr 等字段；
     * {@code ok=false} 时 {@code error.code} 标识失败类型，{@code error.details} 附带结构化上下文。
     */
    public PromptText executePythonPrompt(String code, String dataset_ids, String manifest_ids, String libraries, Integer timeout_seconds) {
        return executePythonInternal(code, dataset_ids, manifest_ids, libraries, timeout_seconds);
    }

    public PromptText executePythonPrompt(String code, String dataset_ids, String libraries, Integer timeout_seconds) {
        return executePythonPrompt(code, dataset_ids, null, libraries, timeout_seconds);
    }

    private PromptText executePythonInternal(String code, String dataset_ids, String manifest_ids, String libraries, Integer timeout_seconds) {
        long toolStartMs = System.currentTimeMillis();
        try {
            long prepareStartMs = System.currentTimeMillis();

            // --- 第一阶段：解析入参中的编号字符串 ---
            // LLM 可能传入逗号分隔数字，也可能传入 JSON 数组形态（如 "[1, 3]"），统一经 parseDatasetIds 规范化。
            String[] parsedDatasetNumbers = parseDatasetIds(dataset_ids);
            String[] parsedManifestNumbers = parseDatasetIds(manifest_ids);
            // 014-data-04 两套标识分流：ds_ 前缀 token 是 DataFrog 平台数据对象，走平台对象分支；
            // 其余 token 维持原 run 级编号语义不动。混传（数字 + ds_）支持，任一 ds_ 解析/校验
            // 失败则整个调用结构化失败，不创建沙箱任务。
            String[] runLevelDatasetTokens = new String[parsedDatasetNumbers.length];
            int runLevelTokenCount = 0;
            List<String> platformObjectIds = new ArrayList<>();
            for (String token : parsedDatasetNumbers) {
                if (token != null && token.startsWith(PLATFORM_OBJECT_ID_PREFIX)) {
                    if (!platformObjectIds.contains(token)) {
                        platformObjectIds.add(token);
                    }
                } else {
                    runLevelDatasetTokens[runLevelTokenCount++] = token;
                }
            }
            String[] numericDatasetTokens = java.util.Arrays.copyOf(runLevelDatasetTokens, runLevelTokenCount);

            // --- 第二阶段：读取当前 agent 运行的 registry 快照 ---
            // dataset_ids 与 manifest_ids 均为当前 agent 运行内的局部编号（由 listMyData 分配），
            // 不是持久化层的 originalId，也不是磁盘路径。registry 负责把编号映射为
            // AgentRunDatasetEntry（含 originalId、sortKey、fromTsCode 等字段）。
            // dataset 与 manifest 使用两套独立编号空间，各自单独解析。
            String runId = AgentContext.getRunId();
            AgentRunDatasetRegistry registry = this.agentRunDatasetRegistry;
            // 临时沙箱必须挂新数据；已启用持久工作区的 Run 可以只读取上次调用留下的文件。
            boolean workspaceEnabled = runId != null && !runId.isBlank()
                    && pythonWorkspaceEnabledForRun(runId);
            if (parsedDatasetNumbers.length == 0 && parsedManifestNumbers.length == 0
                    && !workspaceEnabled) {
                return fail("executePython", "MISSING_IDS",
                        "dataset_ids and manifest_ids are both empty; at least one is required",
                        Map.of());
            }
            // 编号解析依赖「正在进行的 run」以及已注入的 registry；单元测试或未在 run 内调用时会失败。
            if (runId == null || runId.isBlank() || registry == null) {
                return fail("executePython", "RUN_LEVEL_IDS_UNAVAILABLE",
                        "Agent run-level dataset ids require an active run and AgentRunDatasetRegistry",
                        Map.of("runId", nvl(runId)));
            }
            // 用户删除整棵 Run 前会先持久标记；新脚本不能在封口和删盘期间派发。
            if (agentRunMapper != null && agentRunMapper.isDeletionStarted(runId)) {
                return fail("executePython", "RUN_DELETION_IN_PROGRESS",
                        "The agent run is being deleted; new Python calls are unavailable", Map.of());
            }
            if (agentRunMapper != null && workspaceEnabled) {
                String lifecycle = agentRunMapper.findWorkspaceLifecycleState(runId);
                if ("CLEANING".equals(lifecycle) || "EXPIRED".equals(lifecycle)) {
                    return fail("executePython", "EXPIRED".equals(lifecycle)
                                    ? "WORKSPACE_EXPIRED" : "WORKSPACE_CLEANUP_IN_PROGRESS",
                            "The persistent workspace is unavailable for this run", Map.of());
                }
            }

            // snapshot 含本 run 已注册的全部 dataset / manifest，后续补全成员 dataset 时要查表。
            AgentRunDatasetSnapshot snapshot = registry.snapshot(runId);
            // 合法编号列表仅用于错误提示：解析失败时告诉 LLM 当前 run 里有哪些编号可选。
            List<Integer> legalDatasetNumbers = registry.listDatasetNumbers(runId);
            List<Integer> legalManifestNumbers = registry.listManifestNumbers(runId);

            // resolvedDatasets / resolvedManifests：调用方显式选中的条目，顺序与入参 token 顺序一致。
            // illegalDatasetRefs / illegalManifestRefs：无法解析的 token 及原因，供 fail 响应回填。
            List<AgentRunDatasetEntry> resolvedDatasets = new ArrayList<>();
            List<AgentRunDatasetEntry> resolvedManifests = new ArrayList<>();
            List<Map<String, Object>> illegalDatasetRefs = new ArrayList<>();
            List<Map<String, Object>> illegalManifestRefs = new ArrayList<>();

            resolveRunLevelNumbers(numericDatasetTokens, registry, runId, "dataset",
                    resolvedDatasets, illegalDatasetRefs, false);
            resolveRunLevelNumbers(parsedManifestNumbers, registry, runId, "manifest",
                    resolvedManifests, illegalManifestRefs, true);

            if (!illegalDatasetRefs.isEmpty() || !illegalManifestRefs.isEmpty()) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("illegal_dataset_refs", illegalDatasetRefs);
                details.put("illegal_manifest_refs", illegalManifestRefs);
                details.put("legal_dataset_numbers", legalDatasetNumbers);
                details.put("legal_manifest_numbers", legalManifestNumbers);
                return fail("executePython", "ILLEGAL_RUN_LEVEL_IDS",
                        policy("pythonIllegalRunIdsAdvice"),
                        details);
            }

            // --- 第二阶段附加：ds_ 平台数据对象解析（014-data-04）---
            // 拉全量 part 过 content_checksum 校验（fail-closed）→ parquet 转 CSV（对象名.csv）→
            // 经 DatasetPersistedEvent 登记为本 run 条目（来源 platform_object）。此后与 run 级
            // 数据集同链路：originalId 汇总进 originalIdsToMount、路径映射 CSV 加一行
            // （沙箱内文件名 = 对象名.csv）。挂载顺序：数字 token 条目在前，ds_ 条目按入参顺序随后。
            if (!platformObjectIds.isEmpty()) {
                List<AgentRunDatasetEntry> platformDatasets;
                try {
                    platformDatasets = resolvePlatformObjects(runId, platformObjectIds);
                } catch (PlatformObjectResolutionException resolutionFailure) {
                    return fail("executePython", resolutionFailure.code(),
                            resolutionFailure.getMessage(), resolutionFailure.details());
                }
                resolvedDatasets.addAll(platformDatasets);
            }

            // --- 第三阶段：根据 manifest 补全成员 dataset ---
            // 若调用方只选了 manifest、未显式选 dataset，resolvedDatasets 会为空，
            // writePathsDatasetCsv 只会写出表头。sandbox_runner 因此不会落盘 /sandbox/paths_dataset.csv，
            // Python 侧 af_dataset_loader 会改走旧路径，最终找不到 manifest 成员对应的文件。
            // 此处遍历每个已选 manifest 的 related_dataset_ids（同样使用 run 级编号），
            // 将关联的成员 dataset 写入 relatedDatasets，再与显式选中项合并进 subSnapshot。
            // 挂载顺序为：显式 dataset → 显式 manifest → 由 manifest 推断出的关联 dataset；
            // primaryOriginalId 仍取第一个显式选中项，不受此处补全影响。
            Map<Integer, AgentRunDatasetEntry> datasetByNumber = new HashMap<>();
            for (AgentRunDatasetEntry ds : snapshot.datasets()) {
                datasetByNumber.put(ds.number(), ds);
            }
            // explicitNumbers 记录「已经纳入挂载计划」的 dataset 编号，避免同一成员被多个 manifest 重复添加。
            Set<Integer> explicitNumbers = new HashSet<>(resolvedDatasets.size() * 2);
            for (AgentRunDatasetEntry ds : resolvedDatasets) {
                explicitNumbers.add(ds.number());
            }
            List<AgentRunDatasetEntry> relatedDatasets = new ArrayList<>();
            List<Integer> manifestsWithoutResolvableMembers = new ArrayList<>();
            for (AgentRunDatasetEntry mf : resolvedManifests) {
                int resolvedMemberCount = 0;
                for (String relatedNumberStr : mf.relatedDatasetIds()) {
                    int relatedNumber;
                    try {
                        relatedNumber = Integer.parseInt(relatedNumberStr);
                    } catch (NumberFormatException nfe) {
                        // manifest 元数据异常：related_dataset_ids 里出现了非整数，跳过并打 warn，不阻断整个任务。
                        log.warn("Manifest related_dataset_id is not a run-level number: runId={} manifestId={} value={}",
                                runId, mf.originalId(), relatedNumberStr);
                        continue;
                    }
                    AgentRunDatasetEntry relatedDs = datasetByNumber.get(relatedNumber);
                    if (relatedDs == null) {
                        // manifest 引用了本 run 中不存在的 dataset 编号，同样跳过并打 warn。
                        log.warn("Manifest related_dataset_id not in registry: runId={} manifestId={} number={}",
                                runId, mf.originalId(), relatedNumber);
                        continue;
                    }
                    resolvedMemberCount++;
                    if (explicitNumbers.add(relatedNumber)) {
                        relatedDatasets.add(relatedDs);
                    }
                }
                if (resolvedMemberCount == 0) {
                    manifestsWithoutResolvableMembers.add(mf.number());
                }
            }
            if (!manifestsWithoutResolvableMembers.isEmpty()) {
                return fail("executePython", "MANIFEST_MEMBERS_UNAVAILABLE",
                        "Selected manifest has no resolvable dataset members in the current run",
                        Map.of(
                                "manifest_numbers", manifestsWithoutResolvableMembers,
                                "legal_dataset_numbers", legalDatasetNumbers));
            }

            // --- 第四阶段：汇总挂载列表并生成路径映射 CSV ---
            // originalIdsToMount 的顺序决定 Dubbo 请求里 datasetIds 的排列，也影响 primaryOriginalId 的选取。
            // Python 端 sandbox_runner 按该列表把持久化目录挂载进容器。
            List<String> originalIdsToMount = new ArrayList<>();
            for (AgentRunDatasetEntry ds : resolvedDatasets) {
                originalIdsToMount.add(ds.originalId());
            }
            for (AgentRunDatasetEntry mf : resolvedManifests) {
                originalIdsToMount.add(mf.originalId());
            }
            for (AgentRunDatasetEntry ds : relatedDatasets) {
                originalIdsToMount.add(ds.originalId());
            }
            if (originalIdsToMount.isEmpty() && !workspaceEnabled) {
                return fail("executePython", "EMPTY_RESOLVED_IDS",
                        "No dataset / manifest resolved from dataset_ids / manifest_ids", Map.of());
            }

            // subSnapshot 供 paths_dataset.csv 使用：行集 = 显式 dataset + 推断出的成员 dataset。
            // path_manifest.csv 则写入 snapshot 中的全量 manifest（不仅是调用方选中的那几个），
            // 方便沙箱内 Python 代码按 run 级编号交叉引用任意 manifest。
            List<AgentRunDatasetEntry> allDatasets = new ArrayList<>(resolvedDatasets);
            allDatasets.addAll(relatedDatasets);
            AgentRunDatasetSnapshot subSnapshot = new AgentRunDatasetSnapshot(allDatasets, resolvedManifests);
            // 仅处理工作区已有文件时没有新的输入要挂载。头部-only CSV 也不能发送：
            // Sandbox 会把“给了 CSV 却没有任何数据行”判为配置错误，阻止用户代码运行。
            boolean workspaceFilesOnly = workspaceEnabled && originalIdsToMount.isEmpty();
            String pathsDatasetCsv = workspaceFilesOnly ? ""
                    : AgentRunDatasetCsvWriter.writePathsDatasetCsv(subSnapshot);
            String pathManifestCsv = workspaceFilesOnly ? ""
                    : AgentRunDatasetCsvWriter.writePathManifestCsv(snapshot);

            emitSandboxEvent("sandbox_prepare_registry", Map.of(
                    "durationMs", System.currentTimeMillis() - prepareStartMs,
                    "status", "OK",
                    "datasetCount", resolvedDatasets.size(),
                    "manifestCount", resolvedManifests.size(),
                    "relatedDatasetCount", relatedDatasets.size(),
                    "pathsCsvBytes", pathsDatasetCsv.length(),
                    "manifestCsvBytes", pathManifestCsv.length()
            ));

            // datasetId（单数）字段保留兼容旧接口，取挂载列表首项；完整列表通过 datasetIds（复数）重复字段传递。
            String primaryOriginalId = originalIdsToMount.isEmpty() ? "" : originalIdsToMount.get(0);
            log.info("Executing python task for run-level ids: primary={}, total={}, datasetCount={}, manifestCount={}, relatedDatasetCount={}",
                    primaryOriginalId, originalIdsToMount.size(), resolvedDatasets.size(), resolvedManifests.size(), relatedDatasets.size());

            // 持久操作号先于工作区取得确定；拒绝的脚本不能创建工作区或沙箱任务。
            PromptText riskRefusal = reviewPythonBeforeWorkspace(runId, code);
            if (riskRefusal != null) {
                return riskRefusal;
            }

            // --- 第五阶段：组装 ExecuteRequest 并创建沙箱任务 ---
            ExecuteRequest.Builder requestBuilder = ExecuteRequest.newBuilder()
                    .setCode(nvl(code))
                    .setDatasetId(primaryOriginalId);

            if (workspaceEnabled) {
                AcquireWorkspaceResponse acquired;
                try {
                    acquired = pythonSandboxService.acquireWorkspace(
                            AcquireWorkspaceRequest.newBuilder().setRunId(runId).build());
                } catch (Exception acquireFailure) {
                    ModelSendBlocks.rethrowIfBlocked(acquireFailure);
                    log.warn("当前 Run 暂不能取得 Python 工作区: run={}", runId, acquireFailure);
                    return fail("executePython", "WORKSPACE_ACQUIRE_UNAVAILABLE",
                            "Python workspace acquisition is temporarily unavailable", Map.of());
                }
                if (acquired == null || acquired.hasErrorDetail()
                        || !acquired.getError().isBlank()
                        || acquired.hasWorkspace() == acquired.hasWorkspaceResult()) {
                    return fail("executePython", "WORKSPACE_ACQUIRE_UNAVAILABLE",
                            "Python workspace acquisition returned an invalid or failed response", Map.of());
                }
                if (acquired.hasWorkspaceResult()) {
                    WorkspaceResult result = acquired.getWorkspaceResult();
                    if (result == WorkspaceResult.WORKSPACE_RESULT_UNSPECIFIED
                            || result == WorkspaceResult.UNRECOGNIZED) {
                        return fail("executePython", "WORKSPACE_ACQUIRE_UNAVAILABLE",
                                "Python workspace acquisition returned an unknown result", Map.of());
                    }
                    return fail("executePython", result.name(),
                            "Python workspace cannot be acquired: " + result.name(), Map.of());
                }
                WorkspaceInfo workspace = acquired.getWorkspace();
                if (!runId.equals(workspace.getOwnedByRunId())
                        || workspace.getWorkspaceId().isBlank()
                        || workspace.getWorkspaceGeneration().isBlank()) {
                    return fail("executePython", "WORKSPACE_IDENTITY_CONFLICT",
                            "Python workspace identity does not belong to this run", Map.of());
                }
                String status = workspace.getStatus();
                if (!"active".equals(status)) {
                    String errorCode = switch (status) {
                        case "dirty" -> "WORKSPACE_DIRTY";
                        case "deleting" -> "WORKSPACE_DELETING";
                        case "deleted" -> "WORKSPACE_DELETED";
                        default -> "WORKSPACE_ACQUIRE_UNAVAILABLE";
                    };
                    return fail("executePython", errorCode,
                            "Python workspace is not active: " + status, Map.of());
                }
                requestBuilder.setRunId(runId)
                        .setWorkspaceId(workspace.getWorkspaceId())
                        .setWorkspaceGeneration(workspace.getWorkspaceGeneration());
            }

            // 014-new-03：Run 冻结的 generate_artifacts 开关为 true 时，向沙箱请求收割
            // 任务产物目录的顶层文件；单文件上限与下载侧同一配置（收割进来的必然下载得动）。
            // 上限必须大于 0 才开启收割：Python 契约校验 collect=true 必须携带上限，
            // 而下载侧把 max-bytes 配成 0 表达「不限量」——不设此条件会把开关打开的
            // run 里每个请求都变成契约拒绝（工具完全不可用），故降级为不收割并 warn 一次。
            if (generateArtifactsEnabledForRun(runId)) {
                if (collectArtifactMaxBytes > 0) {
                    requestBuilder.setCollectArtifacts(true)
                            .setCollectArtifactMaxBytes(collectArtifactMaxBytes);
                } else if (collectMaxBytesZeroWarned.compareAndSet(false, true)) {
                    log.warn("agent.artifact.download.max-bytes 配置为 {}（≤0），收割不开启、交付文件不回传；"
                            + "如需收割请把该配置设为正数", collectArtifactMaxBytes);
                }
            }

            for (String oid : originalIdsToMount) {
                requestBuilder.addDatasetIds(oid);
            }

            // libraries 为可选的额外 pip 包列表；沙箱镜像已预装 numpy/pandas 等，未指定则不再安装。
            if (libraries != null && !libraries.isBlank()) {
                for (String lib : libraries.split(",")) {
                    String normalized = lib == null ? "" : lib.trim();
                    if (!normalized.isBlank()) {
                        requestBuilder.addLibraries(normalized);
                    }
                }
            }

            int timeout = (timeout_seconds != null && timeout_seconds > 0) ? timeout_seconds : 30;
            requestBuilder.setTimeoutSeconds(timeout);

            // pathsDatasetCsv / pathManifestCsv 随请求下发，sandbox_runner 写入 /sandbox/ 下供 loader 读取。
            requestBuilder.setPathsDatasetCsv(pathsDatasetCsv);
            requestBuilder.setPathManifestCsv(pathManifestCsv);

            ExecuteRequest legacyRequest = requestBuilder.build();
            // 新调度器版本：这次调用是某个等待组里的一名成员，建好后台任务就交出去，不等结果。
            WaitGroupMemberExecutionContext.Snapshot waitGroupMember =
                    WaitGroupMemberExecutionContext.current();
            if (waitGroupMember != null) {
                return submitForWaitGroup(waitGroupMember, subSnapshot, allDatasets,
                        resolvedManifests, legacyRequest, timeout, toolStartMs);
            }
            if (dataIntenseWiringAvailable()) {
                return executeDataIntense(
                        runId, subSnapshot, allDatasets, resolvedManifests,
                        legacyRequest, timeout, toolStartMs);
            }

            // 生产环境不允许悄悄降级到不带容量管理的老创建路径：
            // 在调用网关之前就失败。对外的错误保持不变，接线细节只进运维日志。
            if (!allowLegacyWithoutCapacity) {
                log.error("sandbox.create.wiringIncomplete: production refuses "
                        + "Legacy create; capacityWiringPresent={}; "
                        + "nonProductionSwitch=sandbox.create.allow-legacy-without-capacity",
                        dataIntenseWiringAvailable());
                emitSandboxToolTotal(toolStartMs, "ERROR", "SANDBOX_CAPACITY_WIRING_INCOMPLETE");
                return fail(
                        "executePython",
                        "SANDBOX_CAPACITY_WIRING_INCOMPLETE",
                        policy("pythonLegacyWiringAdvice"),
                        Map.of());
            }
            log.warn("sandbox.create.legacyWithoutCapacity: allow-legacy-without-capacity=true "
                    + "(NON-PRODUCTION: no global capacity admission, no operationId recovery; "
                    + "must also enable companion Gateway/Python switches as a group)");

            long createStartMs = System.currentTimeMillis();
            installDebugRpcAttachments();
            ExecuteResponse createResp = pythonSandboxService.createTask(legacyRequest);
            emitSandboxEvent("sandbox_create_task", Map.of(
                    "durationMs", System.currentTimeMillis() - createStartMs,
                    "status", createResp.getError() == null || createResp.getError().isEmpty() ? "OK" : "ERROR",
                    "errorCategory", createResp.getError() == null || createResp.getError().isEmpty() ? "" : "CREATE_TASK_FAILED",
                    "taskId", nvl(createResp.getTaskId()),
                    "datasetMountCount", originalIdsToMount.size()
            ));
            if (createResp.getError() != null && !createResp.getError().isEmpty()) {
                return fail("executePython", "CREATE_TASK_FAILED", "Failed to create python sandbox task", Map.of(
                        "message", createResp.getError(),
                        "dataset_id", primaryOriginalId
                ));
            }

            String taskId = createResp.getTaskId();
            log.info("Task created: {}", taskId);

            // --- 第六阶段：轮询任务直至终态或超时 ---
            // maxWaitMs 在声明的 timeout 基础上额外留 5 秒，覆盖沙箱侧排队与收尾延迟。
            long maxWaitMs = timeout * 1000L + 5000;
            long startTime = System.currentTimeMillis();
            int pollIndex = 0;
            String lastRemoteStatus = "";
            while (System.currentTimeMillis() - startTime < maxWaitMs) {
                long pollStartMs = System.currentTimeMillis();
                TaskStatusResponse statusResp = getTaskStatus(taskId);
                String remoteStatus = statusResp == null ? "" : nvl(statusResp.getStatus());
                boolean statusChanged = !remoteStatus.equals(lastRemoteStatus);
                // 调试事件采样：首次、状态变化、以及每 5 次轮询各打一条，避免日志过密。
                if (pollIndex == 0 || statusChanged || pollIndex % 5 == 0) {
                    emitSandboxEvent("sandbox_poll", Map.of(
                            "durationMs", System.currentTimeMillis() - pollStartMs,
                            "status", "OK",
                            "pollIndex", pollIndex,
                            "sinceCreateMs", System.currentTimeMillis() - startTime,
                            "remoteStatus", remoteStatus,
                            "taskId", taskId
                    ));
                }
                lastRemoteStatus = remoteStatus;
                pollIndex++;
                // terminalOutput 对终态返回 JSON 字符串，对 RUNNING 等中间态返回 null，继续轮询。
                PromptText terminal = terminalOutput(taskId, statusResp);
                if (terminal != null) {
                    emitSandboxToolTotal(toolStartMs, "OK", "");
                    return terminal;
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return fail("executePython", "INTERRUPTED", "Task polling interrupted", Map.of("task_id", taskId));
                }
            }

            emitSandboxToolTotal(toolStartMs, "TIMEOUT", "TIMEOUT");
            return fail("executePython", "TIMEOUT", "Sandbox task timed out after " + timeout + "s", Map.of("task_id", taskId));
        } catch (ToolJobInjectedInterruption interruption) {
            // 验收故障点表示当前 worker 必须立即退场。把它转换成普通工具失败会让模型
            // 继续生成并提交节点结果，反而覆盖数据库里等待恢复的 PREPARING/READY 锚点。
            throw interruption;
        } catch (ExternalToolJobPendingException pending) {
            throw pending;
        } catch (WaitGroupMemberPendingException pending) {
            // 等待成员的后台作业已经交出去了。把它转成工具失败文本会让模型以为这次调用结束，
            // 而库里还没有记下这个成员已经派发，所以原样上抛，由派发器写进成员行。
            throw pending;
        } catch (PythonRiskReplayEvidenceMissingException missing) {
            throw missing;
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            log.error("Execute python tool error", e);
            emitSandboxToolTotal(toolStartMs, "ERROR", "TOOL_ERROR");
            return fail("executePython", "TOOL_ERROR", "Python sandbox invocation error", Map.of("message", nvl(e.getMessage())));
        }
    }

    private PromptText reviewPythonBeforeWorkspace(String runId, String code) {
        if (pythonRiskReviewService == null) {
            return fail("executePython", "PYTHON_RISK_REVIEW_UNAVAILABLE",
                    "Python review service is unavailable", Map.of());
        }
        WaitGroupMemberExecutionContext.Snapshot member = WaitGroupMemberExecutionContext.current();
        String toolCallId = member == null
                ? AgentContext.getToolCallId() : member.durableToolCallId();
        if (toolCallId == null || toolCallId.isBlank()) {
            return fail("executePython", "PYTHON_RISK_REVIEW_UNAVAILABLE",
                    "Python review requires a durable tool call identity", Map.of());
        }
        String operationId;
        try {
            operationId = new DataAnalysisOperationIdentity(runId, toolCallId,
                    DATA_ANALYSIS_ATTEMPT).operationId();
        } catch (RuntimeException invalidIdentity) {
            return fail("executePython", "PYTHON_RISK_REVIEW_UNAVAILABLE",
                    "Python review could not determine the durable operation identity", Map.of());
        }
        if (member != null && !operationId.equals(member.expectedOperationId())) {
            return fail("executePython", "WAIT_GROUP_OPERATION_IDENTITY_MISMATCH",
                    "The member's persisted operation identity does not match this call", Map.of());
        }
        PythonRiskReviewService.Evaluation evaluation;
        try {
            evaluation = pythonRiskReviewService.evaluate(operationId, runId, code);
        } catch (PythonRiskReviewService.Unavailable unavailable) {
            log.warn("Python 调用前审查不可用：run={} operation={}", runId, operationId, unavailable);
            return fail("executePython", "PYTHON_RISK_REVIEW_UNAVAILABLE",
                    "Python review is temporarily unavailable", Map.of());
        }
        if (!evaluation.allowed()) {
            return fail("executePython", "PYTHON_RISK_REJECTED",
                    "Python script was rejected before Sandbox dispatch",
                    Map.of("risk_score", evaluation.riskScore()));
        }
        if (evaluation.reused() && !hasTrustworthyReplayRequest(runId, operationId, code, member)) {
            throw new PythonRiskReplayEvidenceMissingException(operationId);
        }
        return null;
    }

    private boolean hasTrustworthyReplayRequest(String runId, String operationId, String code,
                                                WaitGroupMemberExecutionContext.Snapshot member) {
        String requestJson;
        try {
            if (member != null) {
                if (waitGroupStore == null) {
                    return false;
                }
                var stored = waitGroupStore.findMemberByOperation(runId, operationId).orElse(null);
                if (stored == null) {
                    return false;
                }
                WaitMemberDispatchProof proof = WaitMemberDispatchProof.fromJson(
                        objectMapper, stored.getDispatchProofJson()).orElse(null);
                if (proof == null || !proof.replayable() || !operationId.equals(proof.operationId())) {
                    return false;
                }
                requestJson = proof.createRequestJson();
            } else {
                DeploymentIdentity deployment = deploymentIdentityProvider.current();
                AgentRun run = agentRunMapper.findByIdForDeployment(
                        runId, deployment.deploymentId(), processLaneTag());
                if (run == null || run.getToolJobAnchorJson() == null
                        || run.getToolJobAnchorJson().isBlank()) {
                    return false;
                }
                ToolJobAnchor anchor = ToolJobAnchor.fromJson(run.getToolJobAnchorJson());
                if (!operationId.equals(anchor.getOperationId())) {
                    return false;
                }
                requestJson = anchor.getCreateRequestJson();
            }
            if (requestJson == null || requestJson.isBlank()) {
                return false;
            }
            ExecuteRequest.Builder original = ExecuteRequest.newBuilder();
            JsonFormat.parser().merge(requestJson, original);
            return operationId.equals(original.getOperationId()) && code.equals(original.getCode());
        } catch (Exception malformed) {
            ModelSendBlocks.rethrowIfBlocked(malformed);
            log.warn("原 Python 完整请求无法确认：run={} operation={}", runId, operationId, malformed);
            return false;
        }
    }

    private boolean dataIntenseWiringAvailable() {
        return dataAnalysisCapacityService != null
                && dataAnalysisCapacityProperties != null
                && pythonSandboxDispatchStore != null
                && dataAnalysisTerminalRecorder != null;
    }

    // ==================== 两条路径共用的冻结事实 ====================

    /**
     * 一次数据分析调用在建沙箱任务之前冻结下来的事实：预估值、资源档位、canonical 请求规格与请求指纹。
     *
     * <p>旧路径把这些写进 Run 级的长工具进度记录，新调度器版本把它们写进成员行的派发证明。
     * 两边用的是同一份结果，所以只留一处算法。</p>
     */
    private record CapacityPlan(DataAnalysisEstimate estimate,
                                DataAnalysisCapacityProperties.DataAnalysisResourceClassDecision decision,
                                CanonicalSandboxCreateSpec spec,
                                String pythonRequestFingerprint,
                                PythonRepairContext repairContext) {
    }

    /**
     * 「这次调用在冻结事实这一步就被拒绝」时抛的内部异常。
     *
     * <p>冻结这一步只有计算，不占名额、不碰沙箱，所以拒绝就是给模型一段可解释的失败文本。
     * 用异常传出来，是为了让两条路径共用同一段计算，又不必把失败文本从计算里层层返回。</p>
     */
    private static final class DataIntenseRefusal extends RuntimeException {

        private final String code;
        private final Object promptMessage;
        private final Map<String, Object> details;

        DataIntenseRefusal(String code, Object message, Map<String, Object> details) {
            super(message instanceof PromptText text ? text.text() : String.valueOf(message));
            this.promptMessage = message;
            this.code = code;
            this.details = details == null ? Map.of() : details;
        }

        String code() {
            return code;
        }

        Map<String, Object> details() {
            return details;
        }
    }

    /**
     * 冻结这次调用的事实：数据集预估值、资源档位、canonical 请求规格与请求指纹。
     *
     * <p>只有计算，没有副作用。算不出来时抛 {@link DataIntenseRefusal}：元数据缺失、超过硬上限、
     * 计数溢出，以及同一份代码加同一组有效参数刚刚失败过。</p>
     */
    private CapacityPlan planCapacity(String operationId,
                                      AgentRunDatasetSnapshot datasetSnapshot,
                                      List<AgentRunDatasetEntry> datasets,
                                      List<AgentRunDatasetEntry> manifests,
                                      ExecuteRequest baseRequest,
                                      int timeoutSeconds) {
        DataAnalysisEstimate estimate;
        DataAnalysisCapacityProperties.DataAnalysisResourceClassDecision decision;
        try {
            // 聚合所有输入数据集的行数与字节数，不能只看用户传入的逻辑数量。
            long rows = 0L;
            long bytes = 0L;
            for (AgentRunDatasetEntry dataset : datasets) {
                // 元数据不完整时直接拒绝，避免低估资源占用后把超出承载能力的任务放进沙箱。
                DatasetEntryMetadataReader.EntryMetadata metadata = metadataReader.read(dataset);
                if (metadata.rowCount() == null || metadata.bytes() == null) {
                    throw new DataIntenseRefusal("DATA_ANALYSIS_ESTIMATE_UNAVAILABLE",
                            "Dataset row/byte metadata is required before Sandbox admission",
                            Map.of("dataset_id", dataset.originalId(),
                                    "metadata_status", metadata.metadataStatus()));
                }
                rows = Math.addExact(rows, metadata.rowCount());
                bytes = Math.addExact(bytes, metadata.bytes());
            }
            int manifestMembers = manifests.stream()
                    .mapToInt(entry -> entry.relatedDatasetIds().size())
                    .sum();
            /*
             * heavyOperationHints 只能描述“代码将执行高成本操作”这一事实，例如全量排序、
             * 大规模 join 或模型训练；它不是依赖库列表。旧实现把 numpy/pandas 等 libraries
             * 直接塞进 hints，导致任何声明依赖库的小任务先被判为 HEAVY/3，随后容量服务又根据
             * 被清空的 hints 判成 STANDARD/1。estimate 与 reservation 的 class/units 因而漂移，
             * terminal envelope 无法通过一致性校验，容量也永远无法 RELEASE。
             *
             * 当前工具协议尚未提供可信的重操作提示，因此这里显式使用空列表。以后如果要增加
             * 静态代码分析或调用方声明，必须先得到同一个 immutable hints 列表，再同时用于
             * classify 和 DataAnalysisEstimate；严禁在两个阶段分别推断。
             */
            List<String> heavyOperationHints = List.of();
            // 资源档位只在这里冻结一次；后续名额预留、沙箱请求和终态证明都复用它。
            decision = dataAnalysisCapacityProperties.classify(rows, bytes, heavyOperationHints);
            if (decision.outcome()
                    == DataAnalysisCapacityProperties.DataAnalysisResourceClassDecision.Outcome.REJECTED) {
                throw new DataIntenseRefusal("DATA_ANALYSIS_TASK_TOO_LARGE",
                        "Dataset estimate exceeds Sandbox hard limits",
                        Map.of("estimated_rows", rows, "estimated_bytes", bytes));
            }
            // 构造 immutable estimate，后续写入进度记录或派发证明，并在终态处理时再使用。
            estimate = new DataAnalysisEstimate(
                    rows, bytes, datasets.size(), 1.0d, manifestMembers, heavyOperationHints,
                    decision.resourceClass(), decision.capacityUnits());
        } catch (ArithmeticException overflow) {
            throw new DataIntenseRefusal("DATA_ANALYSIS_TASK_TOO_LARGE",
                    "Dataset estimate overflowed admission counters", Map.of());
        }

        long timeoutMillis = timeoutSeconds * 1000L;
        CanonicalSandboxCreateSpec spec = new CanonicalSandboxCreateSpec(
                CanonicalSandboxCreateSpec.CURRENT_SCHEMA_VERSION,
                operationId,
                sha256(baseRequest.getCode()),
                datasetSnapshot.immutableDigest(),
                decision.resourceClass(),
                decision.memoryLimitBytes(),
                timeoutMillis,
                runtimeEnvironmentVersion,
                sha256(baseRequest.getLibrariesList().stream().sorted().collect(Collectors.joining("\n"))),
                sha256(""));
        // 修复判重必须在名额预留与 Sandbox create 之前完成，避免原样重放占用配额。
        String pythonRequestFingerprint = spec.repairRequestFingerprint();
        PythonRepairContext repairContext = AgentContext.getPythonRepairContext();
        if (repairContext != null && repairContext.hasFailed(pythonRequestFingerprint)) {
            throw new DataIntenseRefusal("REPEATED_FAILED_PYTHON_ATTEMPT",
                    policy("pythonRepeatedFailureAdvice"),
                    Map.of("python_repair_attempt", repairContext.repairAttempt(),
                            "request_fingerprint", pythonRequestFingerprint));
        }
        return new CapacityPlan(estimate, decision, spec, pythonRequestFingerprint, repairContext);
    }

    // ==================== 等待成员：建后台任务并把派发证明交出去 ====================

    /**
     * 新调度器版本上的一次 {@code executePython}：把这次调用建成沙箱后台任务，然后立刻交出去。
     *
     * <p>名额预留之后的编排（创建证明落库、幂等创建、取消墓碑与派发证明移交）已下沉到
     * {@link SandboxToolJobLifecycle#dispatchWaitGroupMember}；这里只保留工具自有的
     * 接线检查、成员身份比对与容量事实冻结（planCapacity）。</p>
     */
    private PromptText submitForWaitGroup(WaitGroupMemberExecutionContext.Snapshot member,
                                      AgentRunDatasetSnapshot datasetSnapshot,
                                      List<AgentRunDatasetEntry> datasets,
                                      List<AgentRunDatasetEntry> manifests,
                                      ExecuteRequest baseRequest,
                                      int timeoutSeconds,
                                      long toolStartMs) {
        // 容量账本是写派发证明的前提：没有它就没有名额凭证可写，也没有人能把名额还回去。
        if (!dataIntenseWiringAvailable()) {
            log.error("waitGroup.withoutCapacity: 成员调用缺少容量接线，拒绝建任务 member={}",
                    member.describe());
            emitSandboxToolTotal(toolStartMs, "ERROR", "SANDBOX_CAPACITY_WIRING_INCOMPLETE");
            return fail("executePython", "SANDBOX_CAPACITY_WIRING_INCOMPLETE",
                    "Python sandbox production wiring incomplete; a wait-group member "
                            + "requires capacity reservation and a durable dispatch proof",
                    Map.of());
        }
        // 外部作业身份由调度侧算好、整组落库时已经写进成员行。这里按同一份输入拼出身份对象，
        // 与成员行上的值不一致就什么都不做：建一个库里认不回来的后台任务，比不建更糟。
        DataAnalysisOperationIdentity identity = new DataAnalysisOperationIdentity(
                member.runId(), member.durableToolCallId(), DATA_ANALYSIS_ATTEMPT);
        if (!identity.operationId().equals(member.expectedOperationId())) {
            emitSandboxToolTotal(toolStartMs, "ERROR", "WAIT_GROUP_OPERATION_IDENTITY_MISMATCH");
            return fail("executePython", "WAIT_GROUP_OPERATION_IDENTITY_MISMATCH",
                    "The member's external operation identity does not match the persisted one",
                    Map.of("expected_operation_id", member.expectedOperationId(),
                            "derived_operation_id", identity.operationId()));
        }
        CapacityPlan plan;
        try {
            plan = planCapacity(identity.operationId(), datasetSnapshot, datasets, manifests,
                    baseRequest, timeoutSeconds);
        } catch (DataIntenseRefusal refusal) {
            return fail("executePython", refusal.code(), refusal.promptMessage, refusal.details());
        }
        return SandboxToolJobLifecycle.dispatchWaitGroupMemberText(
                lifecycleDeps(),
                new SandboxToolJobLifecycle.WaitGroupDispatchRequest<>(
                        member, identity, plan.spec(), plan.estimate(), baseRequest,
                        requestAdapter(), runnerAdapter(),
                        ToolJobAnchor.EXECUTE_PYTHON_TOOL, toolStartMs, null));
    }

    private PromptText executeDataIntense(
            String runId,
            AgentRunDatasetSnapshot datasetSnapshot,
            List<AgentRunDatasetEntry> datasets,
            List<AgentRunDatasetEntry> manifests,
            ExecuteRequest baseRequest,
            int timeoutSeconds,
            long toolStartMs) throws Exception {
        // 等待策略必须来自 executor 已冻结的 effective workflow；未知值不能猜成 LINEAR。
        Optional<SandboxJobWaitPolicy> resolvedWaitPolicy =
                SandboxJobWaitPolicy.fromWorkflow(AgentContext.getWorkflow());
        if (resolvedWaitPolicy.isEmpty()) {
            return fail("executePython", "WORKFLOW_MODE_UNAVAILABLE",
                    "executePython requires an effective workflow of linear or dag",
                    Map.of("workflow", nvl(AgentContext.getWorkflow())));
        }
        SandboxJobWaitPolicy waitPolicy = resolvedWaitPolicy.get();

        // toolCallId 来自当前 Todo 的 AgentContext，是跨 worker 恢复的稳定逻辑调用身份。
        String toolCallId = AgentContext.getToolCallId();
        if (toolCallId == null || toolCallId.isBlank()) {
            return fail("executePython", "TOOL_JOB_IDENTITY_UNAVAILABLE",
                    "executePython requires a stable tool call id", Map.of("run_id", runId));
        }
        // operationId 由 runId/toolCallId/attempt 确定性派生，Sandbox create 可据此幂等查找。
        DataAnalysisOperationIdentity identity = new DataAnalysisOperationIdentity(
                runId, toolCallId, DATA_ANALYSIS_ATTEMPT);

        // 预估值、资源档位与 canonical 请求规格在分发之前一次冻结：准入、名额预留、
        // 沙箱请求与终态释放证明都用这同一份结果。
        CapacityPlan plan;
        try {
            plan = planCapacity(identity.operationId(), datasetSnapshot, datasets, manifests,
                    baseRequest, timeoutSeconds);
        } catch (DataIntenseRefusal refusal) {
            return fail("executePython", refusal.code(), refusal.promptMessage, refusal.details());
        }
        DataAnalysisEstimate estimate = plan.estimate();
        CanonicalSandboxCreateSpec spec = plan.spec();
        String pythonRequestFingerprint = plan.pythonRequestFingerprint();

        // reservation（资源名额凭证）拿到手之后，任何退出路径都必须把它释放掉，
        // 或者过户给后台任务继续管理，否则名额会一直占着。
        DataAnalysisReservation reservation;
        try {
            // reserve 在容量账本中创建 PREPARING 状态，可能因服务繁忙拒绝。
            reservation = dataAnalysisCapacityService.reserve(identity, estimate);
        } catch (CapacityAdmissionException admission) {
            String code = admission.reason() == CapacityAdmissionException.Reason.TASK_TOO_LARGE
                    ? "DATA_ANALYSIS_TASK_TOO_LARGE"
                    : "DATA_ANALYSIS_SERVER_BUSY";
            // 名额不足与请求规模超限是明确的容量约束语义；其余 BUSY 原因不猜类别，
            // 走码默认兜底，原码与具体原因文案保留。
            ToolFailureCategory capacityCategory =
                    admission.reason() == CapacityAdmissionException.Reason.TASK_TOO_LARGE
                            || admission.reason() == CapacityAdmissionException.Reason.SERVER_BUSY
                            ? ToolFailureCategory.RATE_LIMITED_OR_CAPACITY
                            : null;
            return fail("executePython", code, admission.getMessage(), Map.of("retryable",
                    admission.reason() != CapacityAdmissionException.Reason.TASK_TOO_LARGE), capacityCategory);
        }

        // 把准入结果与 canonical identity 写入真正发送给 Sandbox 的请求。
        ExecuteRequest request = requestAdapter().enrichWithCapacity(baseRequest, reservation, estimate, spec);

        // 锚点组装与 PREPARING 抢占（四段持久第一段）已下沉到通用生命周期框架；
        // 这里只补 executePython 自有字段（修复计数、finance 通道冻结快照）。
        String canonicalSpecJson = objectMapper.writeValueAsString(spec);
        // createRequestJson 允许进程在 RPC 前后崩溃后重放同一 canonical 请求。
        String createRequestJson = JsonFormat.printer()
                .omittingInsignificantWhitespace().print(request);
        SandboxToolJobLifecycle.PrepareDispatchResult dispatch = SandboxToolJobLifecycle.prepareDispatch(
                pythonSandboxDispatchStore,
                new SandboxToolJobLifecycle.PrepareDispatchRequest(
                        runId,
                        ToolJobAnchor.EXECUTE_PYTHON_TOOL,
                        toolCallId,
                        DATA_ANALYSIS_ATTEMPT,
                        DATA_INTENSE_ANCHOR_SCHEMA_VERSION,
                        identity.operationId(),
                        spec.requestFingerprint(),
                        canonicalSpecJson,
                        createRequestJson,
                        waitPolicy.runDisposition(),
                        waitPolicy.autoResume(),
                        waitPolicy.durableSuspend(),
                        objectMapper.writeValueAsString(reservation),
                        objectMapper.writeValueAsString(estimate),
                        objectMapper.writeValueAsString(datasetSnapshot),
                        datasetSnapshot.immutableDigest(),
                        spec.timeoutMillis(),
                        POLL_INTERVAL_MS),
                extras -> {
                    extras.setPythonRequestFingerprint(pythonRequestFingerprint);
                    // 持久工作区任务可能在沙箱队列中等待，执行超时由沙箱实际开始时刻计。
                    if (!request.getWorkspaceId().isBlank()) {
                        extras.setTimeoutAt(null);
                    }
                    // 新请求已经写了自己的数据库进度记录，上一轮终态后等待启动的修复阶段到此结束。
                    extras.setPythonRepairPending(false);
                    extras.setPythonRepairExhausted(false);
                    if (plan.repairContext() != null) {
                        extras.setPythonRepairAttempt(plan.repairContext().repairAttempt());
                        extras.setPythonFailedRequestFingerprints(plan.repairContext().failedRequestFingerprints());
                    }
                    if (financeRecordChannelConfigLoader != null) {
                        extras.setFinanceRecordLimitsJson(financeRecordChannelConfigLoader.frozenSnapshotJson());
                    }
                });
        if (!dispatch.persisted()) {
            // 未取得 anchor owner 时释放尚未转交的容量。
            SandboxToolJobLifecycle.releasePreDispatch(lifecycleDeps(), reservation);
            // retryable=false：进度记录被别的流程占用时，同一 Run 内立刻重试必然再次失败
            // （曾有模型无停止信号连试 7 次烧完 480 秒的先例），所以直接告诉模型不可重试。
            return fail("executePython", "TOOL_JOB_ANCHOR_INVALID",
                    "Failed to persist PREPARING tool-job anchor",
                    Map.of("operation_id", identity.operationId(), "retryable", false));
        }
        ToolJobAnchor anchor = dispatch.anchor();
        hitFaultPoint(runId, ToolJobFaultInjector.BEFORE_SANDBOX_SUBMIT);

        /*
         * 从数据库里的 PREPARING（准备中）抢占成功开始，DAG 线程的任何异常退场都必须先移交
         * 负责者。局部路径负责更精确的 abort/poll 分类；这里的外层备用路径覆盖序列化、
         * 名额恢复、persistAttached 以及 create 身份不确定等未被局部 catch 的异常。
         *
         * 创建裁决、墓碑、ATTACHED 持久化与两种等待策略的轮询都已下沉到通用生命周期框架，
         * executePython 只提供四个适配器与 finance 终态副作用。
         */
        SandboxToolJobLifecycle.LifecycleDeps deps = lifecycleDeps();
        try {
            SandboxToolJobLifecycle.AttachOutcome attachOutcome = SandboxToolJobLifecycle.attachAfterCreate(
                    deps,
                    new SandboxToolJobLifecycle.AttachAfterCreateRequest<>(
                            runId, identity, spec, request, runnerAdapter(),
                            reservation, estimate, anchor,
                            waitPolicy.durableSuspend(), toolStartMs));
            if (attachOutcome instanceof SandboxToolJobLifecycle.AttachOutcome.FailureText failureText) {
                if (failureText.prompt() == null) throw new world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException(
                        world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked.PROMPT_SOURCE_MISSING, "sandbox-attach");
                return failureText.prompt();
            }
            SandboxToolJobLifecycle.AttachOutcome.Attached attached =
                    (SandboxToolJobLifecycle.AttachOutcome.Attached) attachOutcome;
            String taskId = attached.taskId();
            reservation = attached.reservation();

            // 两种策略先共享极短 fast-path；到期后 LINEAR 才让出 worker，DAG 改为阻塞轮询。
            return SandboxToolJobLifecycle.pollFastPathText(
                    deps,
                    new SandboxToolJobLifecycle.PollRequest(
                            runId, identity, estimate, reservation, anchor, taskId,
                            waitPolicy.durableSuspend(), toolStartMs,
                            runnerAdapter(), resultAdapter(), meteringAdapter(), terminalSideEffect()));
        } catch (Exception lifecycleFailure) {
            ModelSendBlocks.rethrowIfBlocked(lifecycleFailure);
            if (!waitPolicy.durableSuspend()) {
                return SandboxToolJobLifecycle.promoteDagBlockingFailureText(
                        deps,
                        runId,
                        anchor,
                        "DAG_BLOCKING_LIFECYCLE_FAILED",
                        "DAG Sandbox lifecycle failed after durable ownership claim",
                        toolStartMs,
                        Map.of("operation_id", identity.operationId(),
                                "task_id", nvl(anchor.getTaskId()),
                                "message", nvl(lifecycleFailure.getMessage())));
            }
            throw lifecycleFailure;
        }
    }

    private void hitFaultPoint(String runId, String checkpoint) {
        if (toolJobFaultInjector != null) {
            toolJobFaultInjector.hit(runId, checkpoint);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + java.util.HexFormat.of().formatHex(digest);
        } catch (Exception impossible) {
            ModelSendBlocks.rethrowIfBlocked(impossible);
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** 观测事件整体委托给生命周期框架的观测出口，事件名与字段保持原样。 */
    private void emitSandboxEvent(String eventType, Map<String, Object> fields) {
        observability().emit(eventType, fields);
    }

    /** 在发起 Dubbo 调用前安装调试 attachment（委托框架观测出口）。 */
    private void installDebugRpcAttachments() {
        observability().installDebugRpcAttachments();
    }

    /** 工具调用结束时发送汇总事件（委托框架观测出口）。 */
    private void emitSandboxToolTotal(long toolStartMs, String status, String errorCategory) {
        observability().emitToolTotal(toolStartMs, status, errorCategory);
    }

    /**
     * 将调用方传入的编号 token 解析为 registry 条目；解析失败的 token 记入 illegal 列表。
     * dataset 与 manifest 使用独立编号空间，由 {@code kind} 参数决定查哪一侧。
     *
     * @param tokens 经 {@link #parseDatasetIds} 拆分后的字符串，可能含非数字
     * @param registry 当前 run 的数据集注册表
     * @param runId agent 运行 id
     * @param kind {@code "dataset"} 或 {@code "manifest"}，决定查询哪条编号空间，并写入 illegal 的 reason
     * @param resolved 解析成功的条目，按输入顺序追加
     * @param illegal 解析失败的引用，元素含 {@code input} 与 {@code reason}
     * @param allowEmptyTokens 是否跳过空 token；当前两个编号空间均传 {@code false}
     */
    private void resolveRunLevelNumbers(
            String[] tokens,
            AgentRunDatasetRegistry registry,
            String runId,
            String kind,
            List<AgentRunDatasetEntry> resolved,
            List<Map<String, Object>> illegal,
            boolean allowEmptyTokens) {
        // 解析归集语义与 executeQuery 共用 RunLevelIdResolver，这里只留委托。
        RunLevelIdResolver.resolveRunLevelNumbers(tokens, registry, runId, kind, resolved, illegal, allowEmptyTokens);
    }

    /**
     * 「这次 ds_ 平台对象解析被拒绝」的内部异常（014-data-04）。
     *
     * <p>携带结构化失败的 code 与 details，由 executePythonInternal 转成 fail 响应；
     * 任一 ds_ 对象解析/校验失败，整个调用失败，不创建沙箱任务。</p>
     */
    private static final class PlatformObjectResolutionException extends RuntimeException {
        private final String code;
        private final Map<String, Object> details;

        PlatformObjectResolutionException(String code, String message, Map<String, Object> details) {
            super(message);
            this.code = code;
            this.details = details == null ? Map.of() : details;
        }

        String code() {
            return code;
        }

        Map<String, Object> details() {
            return details;
        }
    }

    /**
     * 解析 dataset_ids 里的全部 ds_ 平台数据对象（014-data-04）。
     *
     * <p>每个对象：GetDataObject 拿卡（version 固定取当前 ACTIVE）→ readAllObjectData 拉全量
     * part 并对拼接字节算 sha256 与版本行 content_checksum 比对（不一致即 fail-closed 拒绝，
     * 宁可报错不挂错文件）→ 校验通过后 parquetToCsv 转成 CSV（文件名 = 对象名.csv，校验和只对
     * parquet part 字节算、不算 CSV）→ 写 rowCount 伴随元数据（容量预估的行数来源）→ 经
     * DatasetPersistedEvent 登记为本 run 条目（来源 platform_object，originalId 即 ds_ 对象 id，
     * sortKey 即对象名.csv，沙箱内文件名由此而来）。part 临时文件转换后即删。</p>
     *
     * @return 每个对象对应的 run 级 dataset 条目（registry 已分配编号）
     */
    private List<AgentRunDatasetEntry> resolvePlatformObjects(String runId, List<String> platformObjectIds) {
        if (dataFrogObjectClient == null || eventPublisher == null) {
            throw new PlatformObjectResolutionException("PLATFORM_OBJECT_CHANNEL_UNAVAILABLE",
                    "Platform object channel is not wired; ds_ ids cannot be mounted in this deployment",
                    Map.of("platform_object_ids", platformObjectIds));
        }
        List<AgentRunDatasetEntry> resolved = new ArrayList<>(platformObjectIds.size());
        for (String objectId : platformObjectIds) {
            resolved.add(mountPlatformObject(runId, objectId));
        }
        return resolved;
    }

    /** 单个平台对象的「拉取 → 校验 → 转 CSV → 登记」全流程；任一步失败抛 PlatformObjectResolutionException。 */
    private AgentRunDatasetEntry mountPlatformObject(String runId, String objectId) {
        // part 临时目录按调用唯一：不同 run / 不同版本并发挂同一对象时互不踩踏。
        Path partsDir = Paths.get(platformObjectStorageRoot, "platform_objects", objectId,
                "parts-" + java.util.UUID.randomUUID());
        DataFrogObjectClient.ObjectContent content;
        try {
            content = dataFrogObjectClient.readAllObjectData(objectId, 0, partsDir);
        } catch (DataFrogObjectClient.ChecksumMismatchException mismatch) {
            // fail-closed：拼接字节与登记卡 content_checksum 不一致，宁可报错不挂错文件。
            throw new PlatformObjectResolutionException("PLATFORM_OBJECT_CHECKSUM_MISMATCH",
                    "Platform object content checksum mismatch; refuse to mount corrupted data",
                    Map.of("object_id", objectId,
                            "expected_checksum", mismatch.expected(),
                            "actual_checksum", mismatch.actual()));
        } catch (RuntimeException readFailure) {
            throw new PlatformObjectResolutionException("PLATFORM_OBJECT_UNAVAILABLE",
                    "Platform object is unavailable: " + readFailure.getMessage(),
                    Map.of("object_id", objectId));
        }

        String csvBaseName = platformObjectFileName(content.card().getName(), objectId);
        Path objectDir = Paths.get(platformObjectStorageRoot, "platform_objects", objectId,
                "v" + content.version());
        Path csvPath = objectDir.resolve(csvBaseName + ".csv");
        try {
            dataFrogObjectClient.parquetToCsv(content.partFiles(), csvPath);
        } catch (RuntimeException convertFailure) {
            throw new PlatformObjectResolutionException("PLATFORM_OBJECT_CONVERT_FAILED",
                    "Failed to convert platform object parquet to CSV: " + convertFailure.getMessage(),
                    Map.of("object_id", objectId));
        } finally {
            // part 临时文件转换完即删（尽力清理，失败不阻断主流程）。
            for (Path partFile : content.partFiles()) {
                try {
                    Files.deleteIfExists(partFile);
                } catch (IOException cleanupFailure) {
                    log.warn("平台对象 part 临时文件清理失败: {}", partFile, cleanupFailure);
                }
            }
            try {
                Files.deleteIfExists(partsDir);
            } catch (IOException dirCleanupFailure) {
                log.warn("平台对象 part 临时目录清理失败: {}", partsDir, dirCleanupFailure);
            }
        }

        // rowCount 伴随元数据：容量准入的行数来源（DatasetEntryMetadataReader 侧读 <stem>.meta.json）。
        try {
            Files.createDirectories(objectDir);
            Path metaPath = objectDir.resolve(csvBaseName + ".meta.json");
            Files.writeString(metaPath, "{\"rowCount\":" + content.card().getRowCount()
                    + ",\"format\":\"csv\"}", StandardCharsets.UTF_8);
        } catch (IOException metaFailure) {
            throw new PlatformObjectResolutionException("PLATFORM_OBJECT_CONVERT_FAILED",
                    "Failed to write platform object CSV metadata: " + metaFailure.getMessage(),
                    Map.of("object_id", objectId));
        }

        // 与取数工具产出 dataset 同一登记入口：发布 DatasetPersistedEvent，registry 分配 run 级编号。
        // 来源标记 platform_object：listMyData 的 run 数据集区跳过这类条目（平台条目区只以 ds_ 标识展示）。
        String sortKey = csvBaseName + ".csv";
        eventPublisher.publishEvent(new DatasetPersistedEvent(
                this, runId, objectId, csvPath.toString(), null, sortKey,
                DatasetPersistedEvent.SOURCE_PLATFORM_OBJECT));
        registerPlatformObjectArtifact(objectId, objectDir);

        AgentRunDatasetEntry entry = agentRunDatasetRegistry.snapshot(runId).datasets().stream()
                .filter(e -> objectId.equals(e.originalId()))
                .findFirst()
                .orElse(null);
        if (entry == null) {
            throw new PlatformObjectResolutionException("PLATFORM_OBJECT_REGISTER_FAILED",
                    "Platform object CSV was not registered into the run registry",
                    Map.of("object_id", objectId));
        }
        log.info("平台对象已登记为本 run 数据集: runId={} objectId={} number={} csv={}",
                runId, objectId, entry.number(), csvPath);
        return entry;
    }

    /** 平台对象 CSV 目录的持久化登记（TTL 与 Run 删除清理）；失败只 warn，不影响挂载。 */
    private void registerPlatformObjectArtifact(String objectId, Path objectDir) {
        if (persistentArtifactRegistry == null) {
            return;
        }
        try {
            persistentArtifactRegistry.registerExternal("dataset", objectId, "platform_object",
                    objectDir.toAbsolutePath().normalize(), PLATFORM_OBJECT_ARTIFACT_TTL_HOURS, false);
        } catch (Exception registrationFailure) {
            ModelSendBlocks.rethrowIfBlocked(registrationFailure);
            log.warn("平台对象 CSV 目录持久化登记失败（不影响本次挂载）: objectId={} err={}",
                    objectId, registrationFailure.getMessage());
        }
    }

    /** 对象名做安全文件名：去路径分隔与非法字符、限长；空白名回退为对象 id。 */
    private static String platformObjectFileName(String objectName, String objectId) {
        String raw = objectName == null ? "" : objectName.trim();
        if (raw.isEmpty()) {
            raw = objectId;
        }
        String cleaned = raw.replaceAll("[/\\\\:*?\"<>|\\s]+", "_");
        if (cleaned.length() > PLATFORM_OBJECT_NAME_MAX_CHARS) {
            cleaned = cleaned.substring(0, PLATFORM_OBJECT_NAME_MAX_CHARS);
        }
        return cleaned;
    }


    /** 查询沙箱任务当前状态；每次 Dubbo 调用前都会尝试安装调试 attachment。 */
    private TaskStatusResponse getTaskStatus(String taskId) {
        installDebugRpcAttachments();
        return pythonSandboxService.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId(taskId).build()
        );
    }

    /**
     * 根据远程任务状态决定是否已到达终态。
     * <ul>
     *   <li>{@code SUCCEEDED}：拉取 stdout/stderr，经 {@link #formatResult} 包装为 JSON 返回</li>
     *   <li>{@code FAILED} / {@code CANCELED} / {@code NOT_FOUND}：构造带 error.code 的失败 JSON</li>
     *   <li>其余状态（如 RUNNING）：返回 {@code null}，由轮询循环继续等待</li>
     * </ul>
     */
    private PromptText terminalOutput(String taskId, TaskStatusResponse statusResp) {
        String status = statusResp.getStatus();
        if ("SUCCEEDED".equals(status)) {
            TaskResultResponse result = fetchTerminalResult(taskId);
            if (result == null) {
                return resultLostFailure();
            }
            // 共用的金融载荷判断：检测到载荷说明金融接线未就位，拒绝把带标记的输出交给模型。
            if (FinanceRecordDecoder.hasFinancePayload(result.getStdout(), result.hasFinanceRecordChannel())) {
                return unavailableFinanceWiringFailure();
            }
            return formatResultText(status, result, null);
        }
        if ("FAILED".equals(status)) {
            TaskResultResponse result = fetchTerminalResult(taskId);
            if (result != null) {
                if (FinanceRecordDecoder.hasFinancePayload(result.getStdout(), result.hasFinanceRecordChannel())) {
                    return unavailableFinanceWiringFailure();
                }
                return formatResultText(status, result, null);
            }
            return formatter().formatFailureText(
                    "", nvl(statusResp.getError()),
                    FinanceToolResultFormatter.FailureDetail.withPrompts("PYTHON_EXECUTION_FAILED", PromptText.runtimeData("Python 执行失败"), true, terminalPolicies().instruction("pythonStatusFailureAction")));
        }
        if ("CANCELED".equals(status)) {
            TaskResultResponse result = fetchTerminalResult(taskId);
            if (result != null) {
                if (FinanceRecordDecoder.hasFinancePayload(result.getStdout(), result.hasFinanceRecordChannel())) {
                    return unavailableFinanceWiringFailure();
                }
                return formatResultText(status, result, null);
            }
            return formatter().formatFailureText(
                    "", "",
                    FinanceToolResultFormatter.FailureDetail.withPrompts("PYTHON_EXECUTION_CANCELED", PromptText.runtimeData("Python 执行已取消"), false, terminalPolicies().instruction("pythonCanceledAction")));
        }
        if ("NOT_FOUND".equals(status)) {
            return resultLostFailure();
        }
        return null;
    }

    /**
     * Fetches the complete terminal payload for the legacy polling path.
     *
     * <p>Failed and canceled executions can still carry bounded stdout/stderr. They must use the
     * same public failure formatter as the durable path instead of losing those diagnostics. A
     * transient read failure is represented as an absent result so the caller can return a
     * deterministic result-lost/status-only failure without exposing RPC details.</p>
     */
    private TaskResultResponse fetchTerminalResult(String taskId) {
        long fetchStartMs = System.currentTimeMillis();
        TaskResultResponse result = null;
        String fetchStatus = "OK";
        try {
            installDebugRpcAttachments();
            result = pythonSandboxService.getTaskResult(
                    GetTaskResultRequest.newBuilder().setTaskId(taskId).build());
            if (result == null) {
                fetchStatus = "EMPTY";
            }
            return result;
        } catch (Exception exception) {
            ModelSendBlocks.rethrowIfBlocked(exception);
            fetchStatus = "ERROR";
            log.warn("Unable to fetch terminal sandbox result: taskId={}, error={}",
                    taskId, exception.getMessage());
            return null;
        } finally {
            emitSandboxEvent("sandbox_fetch_result", Map.of(
                    "durationMs", System.currentTimeMillis() - fetchStartMs,
                    "status", fetchStatus,
                    "taskId", nvl(taskId),
                    "exitCode", result == null ? -1 : result.getExitCode(),
                    "stdoutLen", result == null ? 0 : nvl(result.getStdout()).length(),
                    "stderrLen", result == null ? 0 : nvl(result.getStderr()).length()
            ));
        }
    }

    private PromptText unavailableFinanceWiringFailure() {
        return formatter().formatFailureText("", "", FinanceToolResultFormatter.FailureDetail.withPrompts("FINANCE_RECORD_DURABLE_WIRING_UNAVAILABLE", PromptText.runtimeData("结构化金融结果暂时无法安全保存"), false, terminalPolicies().instruction("pythonFinanceWiringAction")));
    }

    private PromptText resultLostFailure() {
        return formatter().formatFailureText("", "", FinanceToolResultFormatter.FailureDetail.withPrompts("PYTHON_RESULT_LOST", PromptText.runtimeData("Python 执行结果已丢失"), false, terminalPolicies().instruction("pythonResultLostAction")));
    }

    /**
     * 把 LLM 或 Java 调用方传入的编号字符串拆成 token 数组。
     * 兼容两种常见形态：逗号分隔的纯数字串，以及 JSON 数组字符串（含可选的双引号包裹）。
     * 会去重并保持首次出现顺序，避免重复挂载同一 dataset。
     */
    private String[] parseDatasetIds(String datasetIds) {
        // 拆分语义与 executeQuery 共用 RunLevelIdResolver.parseIds，这里只留委托。
        return RunLevelIdResolver.parseIds(datasetIds);
    }

    /**
     * 把一次已经确认终态的沙箱任务结果包成模型看到的那份 JSON。
     *
     * <p>同步执行与后台等待组成员接回共用 {@link PythonSandboxJobResultAdapter}。
     * stdout 或通道元数据里带有金融记录时，先按冻结配置提取、落库，再把去掉标记后的正文交给格式化；
     * 两参数入口给测试和旧调用方，身份字段为空时仍会按当前结果体判断要不要走通道。</p>
     */
    public String formatTerminalResult(String status, TaskResultResponse result) {
        return formatTerminalResult(status, result, null, null, null, null);
    }

    /**
     * 等待组成员接回：带上 Run、待办节点、工具调用身份，金融通道才能按同一套键落库。
     */
    public String formatTerminalResult(String status,
                                       TaskResultResponse result,
                                       String runId,
                                       String userId,
                                       String todoId,
                                       String toolCallId) {
        FinanceRecordExtractionResult finance = extractFinanceIfPresent(
                runId, userId, todoId, toolCallId, status, result);
        return formatResult(status, result, finance);
    }

    /**
     * 把沙箱执行结果转为工具统一的 JSON 响应（委托结果适配器；proto 先映射成工具中立视图）。
     */
    private String formatResult(
            String status,
            TaskResultResponse result,
            FinanceRecordExtractionResult financeResult) {
        return resultAdapter().formatTerminalResult(
                runnerAdapter().toTerminalView(result, status), financeResult);
    }

    public PromptText formatTerminalResultText(String status, TaskResultResponse result,
                                               String runId, String userId, String todoId, String toolCallId) {
        FinanceRecordExtractionResult finance = extractFinanceIfPresent(runId, userId, todoId, toolCallId, status, result);
        return formatResultText(status, result, finance);
    }

    private PromptText formatResultText(String status, TaskResultResponse result,
                                       FinanceRecordExtractionResult financeResult) {
        return resultAdapter().resolveTerminalText(runnerAdapter().toTerminalView(result, status), financeResult).output();
    }

    private FinanceRecordExtractionResult processFinanceResult(
            String runId,
            DataAnalysisOperationIdentity identity,
            ToolJobAnchor anchor,
            String status,
            TaskResultResponse result) {
        if (result == null
                || !FinanceRecordDecoder.hasFinancePayload(result.getStdout(), result.hasFinanceRecordChannel())) {
            return null;
        }
        if (financeRecordChannelProcessor == null || financeRecordChannelConfigLoader == null) {
            throw new FinanceRecordProcessingException(
                    "FINANCE_RECORD_PROCESSOR_UNAVAILABLE",
                    "Finance record processor/config loader is unavailable");
        }
        if (anchor.getFinanceRecordLimitsJson() == null
                || anchor.getFinanceRecordLimitsJson().isBlank()) {
            throw new FinanceRecordProcessingException(
                    "FINANCE_RECORD_CONFIG_SNAPSHOT_MISSING",
                    "Finance record payload is present but the frozen configuration snapshot is missing");
        }
        return processFinanceWithSnapshot(
                runId,
                AgentContext.getUserId(),
                anchor.getTodoId(),
                identity.toolCallId(),
                anchor.getTaskId(),
                "sync",
                status,
                result,
                anchor.getFinanceRecordLimitsJson());
    }

    /**
     * 等待组成员接回没有 Run 级锚点：stdout 或通道元数据带金融记录时，用当前冻结配置提取并落库。
     * 没有金融载荷时返回空，格式化仍走普通 stdout。
     */
    private FinanceRecordExtractionResult extractFinanceIfPresent(
            String runId,
            String userId,
            String todoId,
            String toolCallId,
            String status,
            TaskResultResponse result) {
        if (result == null
                || !FinanceRecordDecoder.hasFinancePayload(result.getStdout(), result.hasFinanceRecordChannel())) {
            return null;
        }
        if (financeRecordChannelProcessor == null || financeRecordChannelConfigLoader == null) {
            throw new FinanceRecordProcessingException(
                    "FINANCE_RECORD_PROCESSOR_UNAVAILABLE",
                    "Finance record processor/config loader is unavailable");
        }
        String snapshotJson = financeRecordChannelConfigLoader.frozenSnapshotJson();
        if (snapshotJson == null || snapshotJson.isBlank()) {
            throw new FinanceRecordProcessingException(
                    "FINANCE_RECORD_CONFIG_SNAPSHOT_MISSING",
                    "Finance record payload is present but the frozen configuration snapshot is missing");
        }
        String taskId = result.getTaskId();
        return processFinanceWithSnapshot(
                firstNonBlank(runId, AgentContext.getRunId()),
                firstNonBlank(userId, AgentContext.getUserId()),
                firstNonBlank(todoId, AgentContext.getTodoId()),
                firstNonBlank(toolCallId, AgentContext.getToolCallId()),
                taskId,
                "wait-member",
                status,
                result,
                snapshotJson);
    }

    private FinanceRecordExtractionResult processFinanceWithSnapshot(
            String runId,
            String userId,
            String todoId,
            String toolCallId,
            String taskId,
            String entryPoint,
            String status,
            TaskResultResponse result,
            String snapshotJson) {
        FinanceRecordChannelConfigLoader.Snapshot frozen =
                financeRecordChannelConfigLoader.parseFrozenSnapshot(snapshotJson);
        return financeRecordChannelProcessor.process(new FinanceRecordExtractionRequest(
                runId,
                userId,
                todoId,
                toolCallId,
                entryPoint,
                taskId,
                status,
                result.getExitCode(),
                result.getStdout(),
                result.getStderr(),
                FinanceRecordProtoAdapter.channelMetadata(result),
                FinanceRecordProtoAdapter.executionEnvironment(result),
                frozen.targetEnvironment(),
                frozen.limits()));
    }

    private static String firstNonBlank(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred;
        }
        return fallback;
    }

    private FinanceToolResultFormatter formatter() {
        return financeToolResultFormatter;
    }

    /** 构造 {@code ok=true} 的标准 JSON 工具响应。 */
    private String ok(String tool, Map<String, Object> data) {
        return SandboxJobResponses.ok(objectMapper, tool, data);
    }

    /** 构造 {@code ok=false} 的标准 JSON 工具响应；{@code details} 供 LLM 或上层做结构化重试。 */
    private PromptText fail(String tool, String code, Object message, Map<String, Object> details) {
        return ProducerPromptTexts.failure(objectMapper, tool, code, message, details, Map.of(), null);
    }

    /** 带失败类别的重载：构造点掌握具体原因（如容量准入的具体拒绝原因）时显式覆盖兜底映射。 */
    private PromptText fail(String tool, String code, Object message, Map<String, Object> details,
                        ToolFailureCategory category) {
        return ProducerPromptTexts.failure(objectMapper, tool, code, message, details, Map.of(), category);
    }

    /**
     * 构造 {@code ok=false} 的 JSON 工具响应，可在失败时仍附带部分 {@code data}
     *（例如 exit code 非零但 stdout 有内容的场景）。
     */
    private PromptText fail(String tool,
                        String code,
                        Object message,
                        Map<String, Object> details,
                        Map<String, Object> data) {
        return ProducerPromptTexts.failure(objectMapper, tool, code, message, details, data, null);
    }

    private String nvl(String text) {
        return text == null ? "" : text;
    }

    /**
     * 供单元测试与同包代码在构造完成后注入 registry；生产路径走 Spring {@code @Autowired(required=false)}。
     */
    void setAgentRunDatasetRegistry(AgentRunDatasetRegistry registry) {
        this.agentRunDatasetRegistry = registry;
    }
    private TerminalResultPromptTexts terminalPolicies() {
        if (terminalPromptTexts == null) throw new world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException(
                world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked.PROMPT_SOURCE_MISSING, "python-terminal-policy");
        return terminalPromptTexts;
    }

    private PromptText policy(String fragment) {
        if (promptTexts == null) throw new world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException(
                world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked.PROMPT_SOURCE_MISSING, "producer-policy");
        return promptTexts.policy(fragment);
    }

}
