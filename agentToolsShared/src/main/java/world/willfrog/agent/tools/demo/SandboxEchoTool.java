package world.willfrog.agent.tools.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisCapacityService;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisOperationIdentity;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisTerminalRecorder;
import world.willfrog.agent.platform.dataanalysis.DagBlockingWorkerLease;
import world.willfrog.agent.platform.dataanalysis.ToolJobFaultInjector;
import world.willfrog.agent.platform.debug.DebugObservabilityService;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.wait.WaitGroupMemberExecutionContext;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.tools.python.DataAnalysisCapacityProperties;
import world.willfrog.agent.tools.python.PythonSandboxJobMeteringAdapter;
import world.willfrog.agent.tools.python.PythonSandboxJobPort;
import world.willfrog.agent.tools.python.PythonSandboxJobRequestAdapter;
import world.willfrog.agent.tools.python.PythonSandboxJobRunnerAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapterRegistry;
import world.willfrog.agent.tools.sandboxjob.SandboxJobAdapters;
import world.willfrog.agent.tools.sandboxjob.SandboxJobObservability;
import world.willfrog.agent.tools.sandboxjob.SandboxToolJobLifecycle;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceInfo;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 需求 01 第七步 P9 与 P19 演示用的异步沙箱工具（演示补丁，只用于验收，不合入 v1.5）。
 *
 * <p>这个工具把一段固定文本送进 Python 沙箱打印出来，走完整的异步作业路径：等待组成员
 * 上下文、容量名额预留、创建请求落库、沙箱建任务、结果回收。它用来验证「新增一个异步
 * 工具在需求 01 的计数范围内最多修改三个文件」这一结论：本类只在
 * {@code AgentToolRegistry} 登记一行，复用 {@code SandboxJobPort} 端口实现与适配器注册表，
 * 双池编排调度主流程类与全部 MyBatis XML 映射文件零修改。</p>
 *
 * <p>与 executePython 的差别只有两处工具语义：不挂载数据集（Run 创建时冻结了 Python 工作区
 * 开关时改用工作区身份，否则走不带工作区的既有派发路径），代码由工具按入参固定生成，不接受
 * 模型直接写代码。
 * 请求指纹、canonical 规格、容量写入与恢复重放全部复用
 * {@link PythonSandboxJobRequestAdapter}，不在本类重复实现。</p>
 */
@Component
@Slf4j
public class SandboxEchoTool {

    /** 工具名：与注册表登记、路由分支、说明正文三处保持同一个字符串。 */
    public static final String TOOL_NAME = "executeSandboxEcho";

    private static final int POLL_INTERVAL_MS = 1000;
    /** lease 剩余一半时续租，避免每次 fast-path poll 都写 PostgreSQL。 */
    private static final long DAG_LEASE_RENEW_AHEAD_MILLIS =
            DagBlockingWorkerLease.LEASE_DURATION.toMillis() / 2L;
    /** 同一段里重试换的是工具调用身份，外部作业轮次恒从 1 开始（与 executePython 同一约定）。 */
    private static final int DATA_ANALYSIS_ATTEMPT = 1;
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    /**
     * 不带工作区身份时沙箱要求请求必须携带非空数据集编号，否则创建任务直接返回
     * 422「dataset_id must be a non-empty dataset identifier」。演示环境里
     * {@code asset_sql} 是沙箱数据目录下真实存在的空目录，把它作为只读占位编号：
     * 沙箱只会建立空的挂载目录、不复制任何文件，本工具的固定脚本也从不读取数据集。
     * 该常量只服务验收演示，演示分支不合入 v1.5。
     */
    private static final String ECHO_DATASET_ID_PLACEHOLDER = "asset_sql";

    @DubboReference
    private PythonSandboxService pythonSandboxService;

    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private DebugObservabilityService debugObservabilityService;

    @Autowired(required = false)
    private DataAnalysisCapacityService dataAnalysisCapacityService;

    @Autowired(required = false)
    private WaitGroupStore waitGroupStore;

    @Autowired(required = false)
    private DataAnalysisCapacityProperties dataAnalysisCapacityProperties;

    @Autowired(required = false)
    private ToolJobFaultInjector toolJobFaultInjector;

    @Autowired(required = false)
    private DataAnalysisTerminalRecorder dataAnalysisTerminalRecorder;

    @Autowired(required = false)
    private AgentRunMapper agentRunMapper;

    @Autowired(required = false)
    private DeploymentIdentityProvider deploymentIdentityProvider;

    @Value("${agent.tool-job.fast-path-ms:1500}")
    private long fastPathMs = 1500L;

    @Value("${sandbox.runtime-environment-version:python-sandbox-v1}")
    private String runtimeEnvironmentVersion = "python-sandbox-v1";

    private volatile SandboxJobObservability observability;
    private volatile SandboxJobAdapters sandboxJobAdapters;

    @Autowired
    public SandboxEchoTool(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * LangChain4j 暴露给模型的异步入口：把 {@code text} 交给沙箱打印，终态结果回填给模型。
     *
     * <p>必须由双池调度器以等待组成员的身份派发。没有成员上下文时直接拒绝，不降级成同步
     * 轮询：外部任务建出来却没有成员行承载，进程退出就丢结果。</p>
     */
    @Tool
    public String executeSandboxEcho(String text, Integer timeout_seconds) {
        long toolStartMs = System.currentTimeMillis();
        WaitGroupMemberExecutionContext.Snapshot member = WaitGroupMemberExecutionContext.current();
        if (member == null) {
            return fail("WAIT_GROUP_MEMBER_REQUIRED",
                    "executeSandboxEcho 只能由双池调度器以等待组成员身份派发");
        }
        // 外部作业身份由调度侧算好、整组落库时已经写进成员行；这里按同一份输入拼出来核对。
        DataAnalysisOperationIdentity identity = new DataAnalysisOperationIdentity(
                member.runId(), member.durableToolCallId(), DATA_ANALYSIS_ATTEMPT);
        if (!identity.operationId().equals(member.expectedOperationId())) {
            return fail("WAIT_GROUP_OPERATION_IDENTITY_MISMATCH",
                    "等待成员的外部作业身份与落库值不一致");
        }
        if (!lifecycleDeps().wiringAvailable()) {
            return fail("SANDBOX_CAPACITY_WIRING_INCOMPLETE",
                    "容量账本、终态记录器或成员存储接线不完整，拒绝建后台任务");
        }
        String runId = member.runId();
        int timeoutSeconds = (timeout_seconds != null && timeout_seconds > 0)
                ? timeout_seconds : DEFAULT_TIMEOUT_SECONDS;
        try {
            // 与 executePython 同一规则：只有 Run 创建时冻结了 Python 工作区开关，才取得工作区
            // 并把工作区身份写进沙箱请求；开关关闭时走不带工作区的既有派发路径。
            boolean workspaceEnabled = workspaceEnabledForRun(runId);
            ExecuteRequest.Builder requestBuilder = ExecuteRequest.newBuilder()
                    .setCode(echoScript(text))
                    .setTimeoutSeconds(timeoutSeconds);
            if (workspaceEnabled) {
                WorkspaceInfo workspace = acquireWorkspace(runId);
                requestBuilder.setRunId(runId)
                        .setWorkspaceId(workspace.getWorkspaceId())
                        .setWorkspaceGeneration(workspace.getWorkspaceGeneration());
            } else {
                // 无工作区身份时沙箱要求非空数据集编号（参数校验，不是业务数据）。
                requestBuilder.setDatasetId(ECHO_DATASET_ID_PLACEHOLDER);
            }
            ExecuteRequest baseRequest = requestBuilder.build();
            DataAnalysisCapacityProperties.DataAnalysisResourceClassDecision decision =
                    resourceDecision();
            DataAnalysisEstimate estimate = new DataAnalysisEstimate(
                    0L, 0L, 0, 1.0d, 0, java.util.List.of(),
                    decision.resourceClass(), decision.capacityUnits());
            world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec spec =
                    new world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec(
                            world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec
                                    .CURRENT_SCHEMA_VERSION,
                            identity.operationId(),
                            sha256(baseRequest.getCode()),
                            AgentRunDatasetSnapshot.empty().immutableDigest(),
                            decision.resourceClass(),
                            decision.memoryLimitBytes(),
                            timeoutSeconds * 1000L,
                            runtimeEnvironmentVersion,
                            sha256(""),
                            sha256(""));
            return SandboxToolJobLifecycle.dispatchWaitGroupMemberText(
                    lifecycleDeps(),
                    new SandboxToolJobLifecycle.WaitGroupDispatchRequest<>(
                            member, identity, spec, estimate, baseRequest,
                            requestAdapter(), runnerAdapter(), TOOL_NAME, toolStartMs, null)).text();
        } catch (WaitGroupMemberPendingException pending) {
            // 后台作业已经交出去了：原样上抛，由派发器把派发证明写进成员行。
            throw pending;
        } catch (world.willfrog.agent.platform.dataanalysis.ExternalToolJobPendingException pending) {
            throw pending;
        } catch (world.willfrog.agent.platform.dataanalysis.ToolJobInjectedInterruption interruption) {
            // 验收故障点要求当前 worker 立即退场，转成工具失败文本会让模型继续生成并覆盖恢复锚点。
            throw interruption;
        } catch (RuntimeException failure) {
            log.warn("executeSandboxEcho 派发失败: run={} member={}", runId, member.describe(), failure);
            return fail("SANDBOX_ECHO_DISPATCH_FAILED", "异步回显任务派发失败：" + failure.getMessage());
        }
    }

    /**
     * 读取 Run 创建时冻结进 ext JSON 的 Python 工作区开关。
     *
     * <p>规则与生产工具 executePython 完全一致：没有接线（直接构造的旧单元测试）按关闭处理；
     * 找不到运行属于接线错误；ext 里没有这个键按关闭处理。开关关闭时不取得工作区，也不向
     * 沙箱请求写工作区身份，走既有的临时任务派发路径。</p>
     */
    private boolean workspaceEnabledForRun(String runId) {
        if (agentRunMapper == null || deploymentIdentityProvider == null) {
            return false;
        }
        DeploymentIdentity identity = deploymentIdentityProvider.current();
        AgentRun run = agentRunMapper.findByIdForDeployment(
                runId, identity.deploymentId(), identity.laneTag());
        if (run == null) {
            throw new IllegalStateException("当前部署找不到回显工具所属的运行");
        }
        if (run.getExt() == null || run.getExt().isBlank()) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode ext = objectMapper.readTree(run.getExt());
            if (ext == null || !ext.isObject()) {
                throw new IllegalStateException("运行的 Python 工作区配置不是 JSON 对象");
            }
            com.fasterxml.jackson.databind.JsonNode enabled = ext.path("python_workspace_enabled");
            if (enabled.isMissingNode()) {
                return false;
            }
            if (!enabled.isBoolean()) {
                throw new IllegalStateException("运行的 Python 工作区开关快照格式无效");
            }
            return enabled.booleanValue();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("运行的 Python 工作区开关快照无法读取", e);
        }
    }

    /** 取得或创建当前 Run 的工作区；工作区身份让沙箱允许不挂任何数据集。 */
    private WorkspaceInfo acquireWorkspace(String runId) {
        AcquireWorkspaceResponse acquired = pythonSandboxService.acquireWorkspace(
                AcquireWorkspaceRequest.newBuilder().setRunId(runId).build());
        if (acquired == null || acquired.hasErrorDetail() || !acquired.getError().isBlank()
                || acquired.hasWorkspace() == acquired.hasWorkspaceResult()) {
            throw new IllegalStateException("工作区取得失败或应答无效");
        }
        if (acquired.hasWorkspaceResult()) {
            WorkspaceResult result = acquired.getWorkspaceResult();
            if (result == WorkspaceResult.WORKSPACE_RESULT_UNSPECIFIED || result == WorkspaceResult.UNRECOGNIZED) {
                throw new IllegalStateException("工作区取得返回未知结果");
            }
            throw new IllegalStateException("工作区不可用：" + result.name());
        }
        WorkspaceInfo workspace = acquired.getWorkspace();
        if (!runId.equals(workspace.getOwnedByRunId())
                || workspace.getWorkspaceId().isBlank()
                || workspace.getWorkspaceGeneration().isBlank()) {
            throw new IllegalStateException("工作区身份不属于当前 Run");
        }
        if (!"active".equals(workspace.getStatus())) {
            throw new IllegalStateException("工作区状态不是 active：" + workspace.getStatus());
        }
        return workspace;
    }

    /** 资源档位只在这里冻结一次：零行零字节按标准档处理。 */
    private DataAnalysisCapacityProperties.DataAnalysisResourceClassDecision resourceDecision() {
        if (dataAnalysisCapacityProperties == null) {
            throw new IllegalStateException("容量档位配置未接线");
        }
        DataAnalysisCapacityProperties.DataAnalysisResourceClassDecision decision =
                dataAnalysisCapacityProperties.classify(0L, 0L, java.util.List.of());
        if (decision.outcome()
                == DataAnalysisCapacityProperties.DataAnalysisResourceClassDecision.Outcome.REJECTED) {
            throw new IllegalStateException("零负载请求被判超过沙箱硬上限");
        }
        return decision;
    }

    /** 固定生成的沙箱脚本：把入参文本按行打印出来，不做任何其它动作。 */
    private static String echoScript(String text) {
        return "print(" + pythonStringLiteral(text == null ? "" : text) + ")";
    }

    /** 把任意文本转成 Python 字面量，避免引号与换行破坏脚本。 */
    private static String pythonStringLiteral(String text) {
        StringBuilder out = new StringBuilder(text.length() + 2);
        out.append('"');
        for (char ch : text.toCharArray()) {
            switch (ch) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(ch);
            }
        }
        out.append('"');
        return out.toString();
    }

    private SandboxToolJobLifecycle.LifecycleDeps lifecycleDeps() {
        return new SandboxToolJobLifecycle.LifecycleDeps(
                dataAnalysisCapacityService, dataAnalysisTerminalRecorder,
                waitGroupStore, toolJobFaultInjector, observability(), objectMapper,
                POLL_INTERVAL_MS, DAG_LEASE_RENEW_AHEAD_MILLIS, fastPathMs);
    }

    private SandboxJobObservability observability() {
        SandboxJobObservability current = observability;
        if (current == null) {
            current = new SandboxJobObservability(debugObservabilityService);
            observability = current;
        }
        return current;
    }

    /**
     * 适配器束：请求适配器只换工具名，运行器、计量与端口与 executePython 共用同一实现类。
     * 这正是「新增异步工具不动沙箱端口与编排主流程」的验证点。
     */
    private SandboxJobAdapters sandboxJobAdapters() {
        SandboxJobAdapters current = sandboxJobAdapters;
        if (current == null) {
            synchronized (this) {
                current = sandboxJobAdapters;
                if (current == null) {
                    PythonSandboxJobRequestAdapter protoMechanics = new PythonSandboxJobRequestAdapter();
                    PythonSandboxJobRunnerAdapter runnerAdapter =
                            new PythonSandboxJobRunnerAdapter(pythonSandboxService, observability());
                    current = new SandboxJobAdapters(
                            new SandboxEchoJobRequestAdapter(),
                            runnerAdapter,
                            new SandboxEchoJobResultAdapter(objectMapper),
                            new PythonSandboxJobMeteringAdapter(objectMapper),
                            null,
                            new PythonSandboxJobPort(pythonSandboxService, protoMechanics,
                                    runnerAdapter, observability()));
                    sandboxJobAdapters = current;
                }
            }
        }
        return current;
    }

    /** Spring 装配完成后把适配器束登记进注册表；不走 Spring 的单元测试注册表保持为空。 */
    @PostConstruct
    void registerSandboxJobAdapters() {
        SandboxJobAdapterRegistry.registerEquivalent(sandboxJobAdapters());
    }

    private SandboxEchoJobRequestAdapter requestAdapter() {
        return (SandboxEchoJobRequestAdapter) sandboxJobAdapters().request();
    }

    private PythonSandboxJobRunnerAdapter runnerAdapter() {
        return (PythonSandboxJobRunnerAdapter) sandboxJobAdapters().runner();
    }

    private String fail(String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("ok", false);
        envelope.put("tool", TOOL_NAME);
        envelope.put("error", error);
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception serializationFailure) {
            return "{\"ok\":false,\"tool\":\"" + TOOL_NAME + "\",\"error\":{\"code\":\"" + code + "\"}}";
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }
}
