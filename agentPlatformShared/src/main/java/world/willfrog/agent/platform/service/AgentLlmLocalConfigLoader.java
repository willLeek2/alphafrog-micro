package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.alphafrogmicro.common.config.ConfigLoadStateReporter;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalCachePaths;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalConfigWrittenEvent;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.common.utils.PlaceholderResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 本地 LLM 配置热加载器 —— Nacos 推送的 {@code agent-llm.json} 通过此组件加载到内存。
 *
 * <h2>加载机制</h2>
 * <ol>
 *   <li>Nacos 未启用时，启动通过 {@link #load()} 读 {@code agent.llm.config-file}</li>
 *   <li>Nacos 启用时，启动不读挂载目录里的种子文件。等
 *       {@link NacosMemoryConfigs} 出现该 dataId 的原始字节后再加载。
 *       种子文件里的调度器版本不能压过 Nacos 覆盖。</li>
 *   <li>之后每 10s（可配）消费内存快照；Nacos 推送成功也会立刻强制重读。
 *       成功替换自身快照后发布 {@link AgentLlmSnapshotAppliedEvent}，不调用分发器。</li>
 * </ol>
 *
 * <h2>热配置 {@code prompts} 节的本地文件引用</h2>
 * <p>加载器忽略整节 {@code prompts} 的本地文件引用：带 {@code file:} / {@code file://} / {@code @file:}
 * 前缀的正文，以及不带前缀的专用路径字段 {@code pythonRefineRequirementsFile}、
 * {@code datasetFieldSpecsFile}。这些条目不读盘、不内联；带前缀的正文在快照里清空，
 * 避免未解析引用进入消费路径。文件缺失时仍保存模型地址等其余热配置。</p>
 *
 * <p>讲解材料见 {@code agent-working-docs/code-review/phase2/agent-run-overall/interview-comments-migrated.md}。</p>
 *
 * @see AgentPromptService 运行时正文入口
 * @see AgentLlmProperties 配置结构定义
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AgentLlmLocalConfigLoader implements ApplicationListener<NacosLocalConfigWrittenEvent> {

    static final String DATA_ID = "agent-llm.json";

    private final ObjectMapper objectMapper;

    /**
     * Nacos 缓存文件是 camelCase。解析整份文件时用这份 mapper，不跟应用里可能被改成
     * SNAKE_CASE 的 ObjectMapper 走同一套命名，避免单个字段再补一遍。
     */
    private volatile ObjectMapper llmFileMapper;

    @Value("${agent.llm.config-file:}")
    private String configFile;

    /** 保留该配置项以便存量 YAML 仍能绑定；加载器不再按它解析 prompts 本地文件。 */
    @Value("${agent.llm.prompt-base-dir:}")
    @SuppressWarnings("unused")
    private String promptBaseDir;

    @Value("${spring.application.name:agent-platform}")
    private String serviceName;

    @Value("${spring.application.instance-id:${HOSTNAME:unknown}}")
    private String instanceId;

    @Value("${alphafrog.config.nacos.enabled:false}")
    private boolean nacosEnabled;

    @Value("${AF_CONFIG_NACOS_AGENT_LLM_DATA_ID:" + DATA_ID + "}")
    private String dataId = DATA_ID;

    @Value("${AF_LANE_TRAFFIC_SCOPE_ID:}")
    private String laneTrafficScopeId;

    private volatile boolean syncedFromNacos;

    /** 最近一次重载或解析失败尚未被后续成功加载清除。 */
    private volatile boolean lastReloadFailed;

    @Autowired(required = false)
    private StringRedisTemplate redisTemplate;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;

    @Autowired(required = false)
    private NacosMemoryConfigs nacosMemoryConfigs;

    private volatile String loadedConfigPath = "";
    private volatile long loadedConfigLastModified = Long.MIN_VALUE;
    private volatile byte[] loadedConfigBytes = new byte[0];
    private volatile Map<String, Long> loadedPromptFileModifiedTimes = new LinkedHashMap<>();
    /**
     * 本地配置 + 显式顶层节的原子快照：单次 volatile 读同时拿到两者，
     * 避免 refresh 窗口内旧 config 与新 sections 错配。
     */
    private volatile LocalConfigSnapshot localSnapshot = LocalConfigSnapshot.empty();
    private final Object reloadLock = new Object();
    private final AtomicLong promptReloadFailureCount = new AtomicLong();

    private static final String FILE_PREFIX = "file:";
    private static final String FILE_PREFIX_ALT = "file://";
    private static final String FILE_PREFIX_AT = "@file:";

    @PostConstruct
    public void load() {
        requireMemoryConfigsWhenNacosEnabled();
        if (tryApplyMemory(true)) {
            return;
        }
        if (nacosEnabled) {
            log.info("Nacos 已启用：跳过启动时加载本地种子文件，等 Nacos 把生效配置写入内存快照后再加载");
            return;
        }
        reloadIfNeeded(true);
    }

    @Scheduled(fixedDelayString = "${agent.llm.config-refresh-interval-ms:10000}")
    public void refresh() {
        if (tryApplyMemory(false)) {
            return;
        }
        if (nacosEnabled && !syncedFromNacos) {
            return;
        }
        reloadIfNeeded(false);
    }

    @PreDestroy
    void clearReportedState() {
        ConfigLoadStateReporter.clear(redisTemplate, serviceName, instanceId, resolvedDataId());
    }

    @Override
    public void onApplicationEvent(NacosLocalConfigWrittenEvent event) {
        if (event != null && resolvedDataId().equals(event.getDataId()) && tryApplyMemory(true)) {
            return;
        }
        applyNacosWrittenFile(event == null ? null : event.getTargetFile());
    }

    /**
     * Nacos 已经把生效内容写进 {@code targetFile}。路径对得上才重读，并标记这份缓存可用来冻结新 Run。
     */
    public void applyNacosWrittenFile(String targetFile) {
        if (targetFile == null || targetFile.isBlank()) {
            return;
        }
        String file = resolvedConfigFile();
        if (file.isEmpty()) {
            return;
        }
        Path configured = Paths.get(file).toAbsolutePath().normalize();
        Path written = Paths.get(targetFile).toAbsolutePath().normalize();
        if (!configured.equals(written)) {
            return;
        }
        reloadIfNeeded(true);
        syncedFromNacos = localSnapshot.config() != null;
        if (!syncedFromNacos) {
            log.error("Nacos 已写入 {}，本地加载器没有形成可用快照；新 Run 不得用种子文件冻结调度器版本",
                    written);
        }
    }

    /**
     * Nacos 关闭时，本地文件就是这份配置。Nacos 打开时，必须等它把生效内容写进缓存并加载成功。
     */
    public boolean hotConfigIsAuthoritative() {
        return !nacosEnabled || syncedFromNacos;
    }

    /**
     * 最近一次重载或解析失败尚未被后续成功加载清除。
     *
     * <p>归档密钥清单在此为 true 时不得使用旧快照继续脱敏。</p>
     */
    public boolean lastReloadFailed() {
        return lastReloadFailed;
    }

    private String resolvedConfigFile() {
        return NacosLocalCachePaths.isolate(configFile == null ? "" : configFile.trim(), laneTrafficScopeId);
    }

    private String resolvedDataId() {
        return dataId == null || dataId.isBlank() ? DATA_ID : dataId;
    }

    private void requireMemoryConfigsWhenNacosEnabled() {
        if (nacosEnabled && nacosMemoryConfigs == null) {
            throw new IllegalStateException(
                    "alphafrog.config.nacos.enabled=true 时必须注入 NacosMemoryConfigs，禁止回落读盘");
        }
    }

    private boolean tryApplyMemory(boolean force) {
        if (nacosMemoryConfigs == null) {
            return false;
        }
        Optional<byte[]> payload = nacosMemoryConfigs.get(resolvedDataId());
        if (payload.isEmpty()) {
            return false;
        }
        applyBytes(payload.get(), memoryPathHint(), Long.MIN_VALUE, force, true);
        return true;
    }

    private Path memoryPathHint() {
        String file = resolvedConfigFile();
        if (file.isEmpty()) {
            return null;
        }
        return Paths.get(file).toAbsolutePath().normalize();
    }

    private void reloadIfNeeded(boolean force) {
        String file = resolvedConfigFile();
        if (file.isEmpty()) {
            if (force) {
                log.info("agent.llm.config-file is empty, skip local llm config loading");
            }
            clearLocalConfigIfPresent("agent.llm.config-file is empty");
            return;
        }
        Path path = Paths.get(file).toAbsolutePath().normalize();
        synchronized (reloadLock) {
            if (!Files.exists(path)) {
                if (force && this.localSnapshot.config() == null) {
                    log.info("Local llm config file not found, skip: {}", path);
                } else if (this.localSnapshot.config() != null) {
                    markPromptReloadFailure("config_file_missing");
                    log.error("Local llm config file disappeared; retaining last valid snapshot: {}", path);
                }
                return;
            }
            try {
                long currentModified = Files.getLastModifiedTime(path).toMillis();
                String normalizedPath = path.toString();
                boolean unchanged = normalizedPath.equals(loadedConfigPath) && currentModified == loadedConfigLastModified;
                if (!force && unchanged && !promptFilesChanged()) {
                    reportState(loadedConfigBytes);
                    return;
                }
                byte[] bytes;
                try (InputStream in = Files.newInputStream(path)) {
                    bytes = in.readAllBytes();
                }
                applyBytesUnlocked(bytes, path, currentModified, false);
            } catch (PromptConfigurationException e) {
                markPromptReloadFailure(e.reason());
                log.error("Rejected local llm prompt projection from {}; retaining last valid snapshot: {}",
                        path, e.getMessage());
            } catch (IOException e) {
                markPromptReloadFailure("config_read_or_parse_failed");
                log.error("Failed to load local llm config from {}", path, e);
            }
        }
    }

    private void applyBytes(byte[] bytes, Path pathHint, long lastModified, boolean force, boolean fromNacos) {
        synchronized (reloadLock) {
            if (!force && Arrays.equals(bytes, loadedConfigBytes) && localSnapshot.config() != null) {
                reportState(loadedConfigBytes);
                return;
            }
            try {
                applyBytesUnlocked(bytes, pathHint, lastModified, fromNacos);
            } catch (PromptConfigurationException e) {
                markPromptReloadFailure(e.reason());
                log.error("Rejected local llm prompt projection from {}; retaining last valid snapshot: {}",
                        pathHint, e.getMessage());
            } catch (IOException e) {
                markPromptReloadFailure("config_read_or_parse_failed");
                log.error("Failed to load local llm config from {}", pathHint, e);
            }
        }
    }

    private void applyBytesUnlocked(byte[] bytes, Path pathHint, long lastModified, boolean fromNacos)
            throws IOException {
        JsonNode tree = objectMapper.readTree(bytes);
        tree = preprocessAliasTree(tree);
        java.util.Set<String> topLevelSections = new java.util.LinkedHashSet<>();
        if (tree.isObject()) {
            tree.fieldNames().forEachRemaining(topLevelSections::add);
        }
        AgentLlmProperties parsed = llmFileMapper().treeToValue(tree, AgentLlmProperties.class);
        PlaceholderResolver.resolve(parsed);
        AgentLlmProperties sanitized = sanitize(parsed);
        Map<String, Long> promptFileTimes = resolvePromptFiles(sanitized);
        this.localSnapshot = new LocalConfigSnapshot(
                sanitized, java.util.Collections.unmodifiableSet(topLevelSections));
        this.loadedConfigPath = pathHint == null ? "nacos-memory:" + resolvedDataId() : pathHint.toString();
        this.loadedConfigLastModified = lastModified;
        this.loadedConfigBytes = bytes;
        this.loadedPromptFileModifiedTimes = promptFileTimes;
        this.lastReloadFailed = false;
        if (fromNacos) {
            syncedFromNacos = sanitized != null;
        }
        // 先发布进程内快照应用事件，让 DualPoolDispatcher 立刻把业务准入名额切到新值；
        // 再写 Redis 状态键（一次网络往返）。反过来做的话，往返期间健康读数已是新上限、
        // 实际准入仍是旧上限，新建运行可能被误拒。
        publishSnapshotApplied(sanitized);
        reportState(bytes);
        int endpointModels = 0;
        if (sanitized.getEndpoints() != null) {
            for (AgentLlmProperties.Endpoint endpoint : sanitized.getEndpoints().values()) {
                if (endpoint != null && endpoint.getModels() != null) {
                    endpointModels += endpoint.getModels().size();
                }
            }
        }
        log.info("Loaded local llm config from {} (endpoints={}, topLevelModels={}, endpointModels={}, newRunSchedulerVersion={})",
                loadedConfigPath,
                sanitized.getEndpoints().size(),
                sanitized.getModels().size(),
                endpointModels,
                schedulerVersionOf(sanitized));
    }

    private void publishSnapshotApplied(AgentLlmProperties snapshot) {
        if (eventPublisher == null || snapshot == null) {
            return;
        }
        eventPublisher.publishEvent(new AgentLlmSnapshotAppliedEvent(this, snapshot));
    }

    private void markPromptReloadFailure(String reason) {
        lastReloadFailed = true;
        promptReloadFailureCount.incrementAndGet();
        if (meterRegistry != null) {
            Counter.builder("agent.prompt.config.reload.failures")
                    .description("被拒绝的 Prompt 配置刷新次数")
                    .tag("reason", hasText(reason) ? reason : "unknown")
                    .register(meterRegistry)
                    .increment();
        }
    }

    long promptReloadFailureCount() {
        return promptReloadFailureCount.get();
    }

    private void reportState(byte[] contentBytes) {
        ConfigLoadStateReporter.report(redisTemplate, serviceName, instanceId,
                resolvedDataId(), loadedConfigPath, contentBytes);
    }

    /**
     * 在 Jackson 反序列化前预处理 JSON 树，支持跨层别名映射。
     *
     * <p>T6 canonical 字段与历史/兼容性别名的映射关系如下（canonical 优先）：</p>
     * <ul>
     *   <li>{@code "tool"} 别名 → canonical {@code "tools"}</li>
     *   <li>{@code "agent.llm.request"} 别名 → canonical {@code "runtime.request"}</li>
     * </ul>
     *
     * <p>当 canonical 字段已存在时，alias 只被移除而不会被覆盖，确保配置语义以 canonical 为准。
     * 例如同时出现 {@code "agent.llm.request.maxRetries": 2} 和
     * {@code "runtime.request.maxRetries": 3} 时，最终生效值为 {@code 3}。</p>
     */
    private JsonNode preprocessAliasTree(JsonNode root) {
        if (root == null || !root.isObject()) {
            return root;
        }
        ObjectNode obj = (ObjectNode) root;

        // tool -> tools
        if (obj.has("tool") && !obj.has("tools")) {
            obj.set("tools", obj.remove("tool"));
        }

        // agent.llm.request -> runtime.request
        JsonNode agentNode = obj.path("agent");
        if (agentNode.isObject()) {
            ObjectNode agentObj = (ObjectNode) agentNode;
            JsonNode llmNode = agentObj.path("llm");
            if (llmNode.isObject()) {
                ObjectNode llmObj = (ObjectNode) llmNode;
                if (llmObj.has("request")) {
                    if (!runtimeHasRequest(obj)) {
                        ObjectNode runtimeObj = obj.has("runtime") && obj.path("runtime").isObject()
                                ? (ObjectNode) obj.path("runtime")
                                : obj.putObject("runtime");
                        runtimeObj.set("request", llmObj.path("request"));
                    }
                    // 无论是否发生移动，agent.llm 都不是合法路径，移除以避免 Jackson 未知字段失败
                    agentObj.remove("llm");
                }
            }
            collapseLlmCallCostAliases(agentObj);
        }

        return obj;
    }

    private boolean runtimeHasRequest(ObjectNode root) {
        JsonNode runtime = root.path("runtime");
        return runtime.isObject() && runtime.has("request");
    }

    /**
     * 把三种成本配置段名收成规范键 {@code llmCallCost}。
     * 同时存在时按 {@code llmCallCost} &gt; {@code llm-call-cost} &gt; {@code llm_call_cost} 取第一个非空段。
     */
    private void collapseLlmCallCostAliases(ObjectNode agentObj) {
        JsonNode camel = agentObj.get("llmCallCost");
        JsonNode kebab = agentObj.get("llm-call-cost");
        JsonNode snake = agentObj.get("llm_call_cost");
        if (camel != null && !camel.isNull() && !camel.isMissingNode()) {
            agentObj.remove("llm-call-cost");
            agentObj.remove("llm_call_cost");
            return;
        }
        if (kebab != null && !kebab.isNull() && !kebab.isMissingNode()) {
            agentObj.set("llmCallCost", kebab);
            agentObj.remove("llm-call-cost");
            agentObj.remove("llm_call_cost");
            return;
        }
        if (snake != null && !snake.isNull() && !snake.isMissingNode()) {
            agentObj.set("llmCallCost", snake);
            agentObj.remove("llm_call_cost");
        }
    }

    /**
     * 获取当前内存中已加载的 LLM 配置（热加载生效后的最新版本）。
     * 如果配置文件不存在或尚未加载成功，返回 {@code Optional.empty()}，
     * 调用方会 fallback 到 Spring Boot 静态配置（{@code application.yml}）。
     *
     * @return 当前生效的配置，可能为 empty
     */
    public Optional<AgentLlmProperties> current() {
        return Optional.ofNullable(localSnapshot.config());
    }

    /**
     * 当前本地配置的原子快照（config 与显式顶层节同源、单次 volatile 读取）。
     * 需要同时判断节存在性与读取配置的调用方必须用它，而不是拼接多个 accessor。
     */
    public LocalConfigSnapshot currentSnapshot() {
        return localSnapshot;
    }

    /**
     * 当前本地配置 JSON 是否显式包含指定顶层节（别名预处理后）。
     *
     * <p>用于区分"本地文件没有配置该节"与"该节字段恰好等于默认值"：只有前者才应回退到
     * Spring/Nacos 静态配置，后者必须尊重本地显式取值（例如显式 {@code "enabled": false}）。</p>
     */
    public boolean currentHasTopLevelSection(String section) {
        return section != null && localSnapshot.topLevelSections().contains(section);
    }

    /** 本地配置与显式顶层节的不可变快照（单 volatile 承载，保证读取原子性）。 */
    public record LocalConfigSnapshot(AgentLlmProperties config, java.util.Set<String> topLevelSections) {
        static LocalConfigSnapshot empty() {
            return new LocalConfigSnapshot(null, java.util.Set.of());
        }
    }

    private boolean promptFilesChanged() {
        if (loadedPromptFileModifiedTimes == null || loadedPromptFileModifiedTimes.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, Long> entry : loadedPromptFileModifiedTimes.entrySet()) {
            Path filePath = Paths.get(entry.getKey());
            if (!Files.exists(filePath)) {
                return true;
            }
            try {
                long lastModified = Files.getLastModifiedTime(filePath).toMillis();
                if (lastModified != entry.getValue()) {
                    return true;
                }
            } catch (Exception e) {
                return true;
            }
        }
        return false;
    }

    private void clearLocalConfigIfPresent(String reason) {
        synchronized (reloadLock) {
            if (this.localSnapshot.config() != null) {
                this.localSnapshot = LocalConfigSnapshot.empty();
                this.loadedConfigPath = "";
                this.loadedConfigLastModified = Long.MIN_VALUE;
                this.loadedPromptFileModifiedTimes = new LinkedHashMap<>();
                log.warn("Local llm config cleared: {}", reason);
            }
        }
    }

    /**
     * 忽略热配置 {@code prompts} 整节的本地文件引用：不读盘、不因文件缺失拒绝其余配置。
     * 带 {@code file:} 前缀的正文清空，避免未解析引用进入消费路径。
     * {@code pythonRefineRequirementsFile}、{@code datasetFieldSpecsFile} 等专用路径字段保留字面量，不读文件。
     */
    private Map<String, Long> resolvePromptFiles(AgentLlmProperties cfg) {
        if (cfg != null && cfg.getPrompts() != null) {
            ignorePromptSectionLocalFileRefs(cfg.getPrompts());
        }
        return new LinkedHashMap<>();
    }

    private void ignorePromptSectionLocalFileRefs(AgentLlmProperties.Prompts prompts) {
        clearIfFilePrefixed(prompts::getAgentRunSystemPrompt, prompts::setAgentRunSystemPrompt);
        clearIfFilePrefixed(prompts::getFollowUpSummarySystemPrompt, prompts::setFollowUpSummarySystemPrompt);
        clearIfFilePrefixed(prompts::getTodoPlannerSystemPromptTemplate, prompts::setTodoPlannerSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getWorkflowFinalSystemPrompt, prompts::setWorkflowFinalSystemPrompt);
        clearIfFilePrefixed(prompts::getWorkflowTodoRecoverySystemPrompt, prompts::setWorkflowTodoRecoverySystemPrompt);
        clearIfFilePrefixed(prompts::getParallelPlannerSystemPromptTemplate, prompts::setParallelPlannerSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getParallelFinalSystemPrompt, prompts::setParallelFinalSystemPrompt);
        clearIfFilePrefixed(prompts::getParallelPatchPlannerSystemPromptTemplate, prompts::setParallelPatchPlannerSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getPlanJudgeSystemPromptTemplate, prompts::setPlanJudgeSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getPlanJudgeRuntimeSystemPromptTemplate, prompts::setPlanJudgeRuntimeSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getSemanticJudgeSystemPromptTemplate, prompts::setSemanticJudgeSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getSubAgentPlannerSystemPromptTemplate, prompts::setSubAgentPlannerSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getSubAgentSummarySystemPrompt, prompts::setSubAgentSummarySystemPrompt);
        clearIfFilePrefixed(prompts::getPythonRefineSystemPrompt, prompts::setPythonRefineSystemPrompt);
        clearIfFilePrefixed(prompts::getPythonRefineOutputInstruction, prompts::setPythonRefineOutputInstruction);
        clearIfFilePrefixed(prompts::getOrchestratorPlanningSystemPrompt, prompts::setOrchestratorPlanningSystemPrompt);
        clearIfFilePrefixed(prompts::getOrchestratorSummarySystemPrompt, prompts::setOrchestratorSummarySystemPrompt);
        clearIfFilePrefixed(prompts::getPlanningAnalysisStage, prompts::setPlanningAnalysisStage);
        clearIfFilePrefixed(prompts::getPlanningStructuredStage, prompts::setPlanningStructuredStage);
        clearIfFilePrefixed(prompts::getPlanningLinearModeGuidance, prompts::setPlanningLinearModeGuidance);
        clearIfFilePrefixed(prompts::getPlanningDagModeGuidance, prompts::setPlanningDagModeGuidance);
        clearIfFilePrefixed(prompts::getPlanningLinearConstraint, prompts::setPlanningLinearConstraint);
        clearIfFilePrefixed(prompts::getPythonRepairStageInstruction, prompts::setPythonRepairStageInstruction);
        clearIfFilePrefixed(prompts::getEmptyOutputRecoveryStageInstruction, prompts::setEmptyOutputRecoveryStageInstruction);
        clearIfFilePrefixed(prompts::getBudgetLastMileStageInstruction, prompts::setBudgetLastMileStageInstruction);
        clearIfFilePrefixed(prompts::getTodoRetryContextInstruction, prompts::setTodoRetryContextInstruction);
        clearIfFilePrefixed(prompts::getPythonRepairContextInstruction, prompts::setPythonRepairContextInstruction);
        clearIfFilePrefixed(prompts::getToolSummarySystemPrompt, prompts::setToolSummarySystemPrompt);
        clearIfFilePrefixed(prompts::getToolSummaryUserPromptTemplate, prompts::setToolSummaryUserPromptTemplate);
        clearIfFilePrefixed(prompts::getToolCapabilityCatalog, prompts::setToolCapabilityCatalog);
        clearIfFilePrefixed(prompts::getDagModeGuidancePrompt, prompts::setDagModeGuidancePrompt);
        clearIfFilePrefixed(prompts::getDagReactSystemPrompt, prompts::setDagReactSystemPrompt);
        clearIfFilePrefixed(prompts::getDagRecoveryJudgeSystemPromptTemplate, prompts::setDagRecoveryJudgeSystemPromptTemplate);
        clearIfFilePrefixed(prompts::getFinanceMethodResolverSystemPrompt, prompts::setFinanceMethodResolverSystemPrompt);
        clearIfFilePrefixed(prompts::getPlanningStrategyStage, prompts::setPlanningStrategyStage);
        clearIfFilePrefixed(prompts::getPlanningTodosStage, prompts::setPlanningTodosStage);
    }

    private void clearIfFilePrefixed(Supplier<String> getter, Consumer<String> setter) {
        if (stripFilePrefix(getter.get()) != null) {
            setter.accept(null);
        }
    }

    private String stripFilePrefix(String text) {
        if (!hasText(text)) {
            return null;
        }
        String raw = text.trim();
        if (raw.startsWith(FILE_PREFIX_ALT)) {
            return raw.substring(FILE_PREFIX_ALT.length()).trim();
        }
        if (raw.startsWith(FILE_PREFIX)) {
            return raw.substring(FILE_PREFIX.length()).trim();
        }
        if (raw.startsWith(FILE_PREFIX_AT)) {
            return raw.substring(FILE_PREFIX_AT.length()).trim();
        }
        return null;
    }

    private boolean hasText(String text) {
        return text != null && !text.trim().isEmpty();
    }

    private ObjectMapper llmFileMapper() {
        ObjectMapper cached = llmFileMapper;
        if (cached != null) {
            return cached;
        }
        synchronized (reloadLock) {
            if (llmFileMapper == null) {
                ObjectMapper copy = objectMapper.copy();
                copy.setPropertyNamingStrategy(PropertyNamingStrategies.LOWER_CAMEL_CASE);
                // 线上热配置会带着已经删掉的功能才认识的键（例如随源码正则预检一起删除的
                // staticPrecheckEnabled）。忽略未知键，不让整份配置因为一个残留键加载失败；
                // Spring Boot 自动装配的 ObjectMapper 本来就是这个行为，这里显式写出来，
                // 让它不依赖注入进来的 mapper 是怎么配的。
                copy.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
                llmFileMapper = copy;
            }
            return llmFileMapper;
        }
    }

    private static String schedulerVersionOf(AgentLlmProperties cfg) {
        if (cfg == null || cfg.getRuntime() == null || cfg.getRuntime().getScheduler() == null) {
            return "-";
        }
        String version = cfg.getRuntime().getScheduler().getNewRunSchedulerVersion();
        return version == null || version.isBlank() ? "-" : version;
    }

    private AgentLlmProperties sanitize(AgentLlmProperties input) {
        AgentLlmProperties cfg = input == null ? new AgentLlmProperties() : input;
        if (cfg.getEndpoints() == null) {
            cfg.setEndpoints(null);
        } else {
            for (AgentLlmProperties.Endpoint endpoint : cfg.getEndpoints().values()) {
                if (endpoint == null) {
                    continue;
                }
                if (endpoint.getModels() == null) {
                    endpoint.setModels(null);
                    continue;
                }
                for (AgentLlmProperties.ModelMetadata metadata : endpoint.getModels().values()) {
                    if (metadata == null) {
                        continue;
                    }
                    if (metadata.getFeatures() == null) {
                        metadata.setFeatures(null);
                    }
                    if (metadata.getValidProviders() == null) {
                        metadata.setValidProviders(null);
                    }
                }
            }
        }
        if (cfg.getModels() == null) {
            cfg.setModels(null);
        }
        if (cfg.getPrompts() == null) {
            cfg.setPrompts(null);
        }
        if (cfg.getRuntime() == null) {
            cfg.setRuntime(null);
        } else {
            sanitizeRuntime(cfg.getRuntime());
        }
        if (cfg.getRuntime() != null && cfg.getRuntime().getMultiTurn() == null) {
            cfg.getRuntime().setMultiTurn(null);
        }
        if (cfg.getRuntime().getMultiTurn().getCompression() == null) {
            cfg.getRuntime().getMultiTurn().setCompression(null);
        } else if (cfg.getRuntime().getMultiTurn().getCompression().getSummaryProviderOrder() == null) {
            cfg.getRuntime().getMultiTurn().getCompression().setSummaryProviderOrder(null);
        }
        if (cfg.getRuntime().getResume() == null) {
            cfg.getRuntime().setResume(null);
        }
        if (cfg.getRuntime().getCache() == null) {
            cfg.getRuntime().setCache(null);
        }
        if (cfg.getRuntime().getPlanning() == null) {
            cfg.getRuntime().setPlanning(null);
        }
        if (cfg.getRuntime().getRunBudget() == null) {
            cfg.getRuntime().setRunBudget(null);
        }
        if (cfg.getPrompts().getPythonRefineRequirements() == null) {
            cfg.getPrompts().setPythonRefineRequirements(null);
        }
        if (cfg.getPrompts().getDatasetFieldSpecs() == null) {
            cfg.getPrompts().setDatasetFieldSpecs(null);
        }
        if (cfg.getAgent() == null) {
            cfg.setAgent(null);
        } else {
            sanitizeAgent(cfg.getAgent());
        }
        if (cfg.getTools() == null) {
            cfg.setTools(null);
        } else {
            sanitizeTools(cfg.getTools());
        }
        if (cfg.getObservability() == null) {
            cfg.setObservability(null);
        }
        if (cfg.getObservability() != null && cfg.getObservability().getOpenrouter() == null) {
            cfg.getObservability().setOpenrouter(null);
        }
        if (cfg.getObservability() != null && cfg.getObservability().getOpenrouter() != null 
                && cfg.getObservability().getOpenrouter().getCostEnrichment() == null) {
            cfg.getObservability().getOpenrouter().setCostEnrichment(null);
        }
        if (cfg.getDebug() == null) {
            cfg.setDebug(null);
        }
        if (cfg.getOpenrouter() == null) {
            cfg.setOpenrouter(null);
        }
        if (cfg.getExecutor() == null) {
            cfg.setExecutor(null);
        } else if (cfg.getExecutor().getParallel() == null) {
            cfg.getExecutor().setParallel(null);
        }
        if (cfg.getEventStore() == null) {
            cfg.setEventStore(null);
        }
        return cfg;
    }

    private void sanitizeRuntime(AgentLlmProperties.Runtime runtime) {
        if (runtime.getExecution() != null && runtime.getExecution().getAdjFactorEnabled() == null) {
            runtime.getExecution().setAdjFactorEnabled(false);
        }
        if (runtime.getRequest() == null) {
            runtime.setRequest(null);
        } else {
            AgentLlmProperties.Request request = runtime.getRequest();
            if (request.getMaxRetries() == null) {
                request.setMaxRetries(3);
            }
            if (request.getRetry() == null) {
                request.setRetry(null);
            } else {
                AgentLlmProperties.Retry retry = request.getRetry();
                if (retry.getBackoffType() == null) {
                    retry.setBackoffType("exponential");
                }
                if (retry.getBaseDelayMs() == null) {
                    retry.setBaseDelayMs(1000L);
                }
                if (retry.getMaxDelayMs() == null) {
                    retry.setMaxDelayMs(4000L);
                }
                if (retry.getJitterMs() == null) {
                    retry.setJitterMs(100L);
                }
            }
        }
        if (runtime.getParallel() == null || runtime.getParallel().getToolWeightedLimit() == null) {
            return;
        }
        AgentLlmProperties.ToolWeightedLimit limit = runtime.getParallel().getToolWeightedLimit();
        if (limit.getTools() == null) {
            return;
        }
        for (AgentLlmProperties.ToolWeightEntry entry : limit.getTools().values()) {
            if (entry != null && entry.getRequiresAdjFactorEnabled() == null) {
                entry.setRequiresAdjFactorEnabled(false);
            }
        }
    }

    private void sanitizeAgent(AgentLlmProperties.Agent agent) {
        if (agent.getWorkspace() == null) {
            agent.setWorkspace(null);
        } else {
            AgentLlmProperties.Workspace workspace = agent.getWorkspace();
            if (workspace.getDump() == null) {
                workspace.setDump(null);
            } else {
                AgentLlmProperties.Dump dump = workspace.getDump();
                if (dump.getTtlHours() == null) {
                    dump.setTtlHours(12);
                }
            }
        }
        if (agent.getDataset() == null) {
            agent.setDataset(null);
        } else {
            AgentLlmProperties.Dataset dataset = agent.getDataset();
            if (dataset.getTtlHours() == null) {
                dataset.setTtlHours(12);
            }
        }
    }

    private void sanitizeTools(AgentLlmProperties.Tools tools) {
        if (tools.getResult() == null) {
            tools.setResult(null);
        } else {
            AgentLlmProperties.ToolResult result = tools.getResult();
            if (result.getMaxStringLength() == null) {
                result.setMaxStringLength(2000);
            }
        }
        if (tools.getSummary() == null) {
            tools.setSummary(null);
        } else {
            AgentLlmProperties.ToolSummary summary = tools.getSummary();
            if (summary.getMaxRetries() == null) {
                summary.setMaxRetries(3);
            }
        }
        if (tools.getReread() == null) {
            tools.setReread(null);
        } else {
            AgentLlmProperties.ToolReread reread = tools.getReread();
            if (reread.getMaxLimit() == null) {
                reread.setMaxLimit(2000);
            }
        }
        if (tools.getRawRef() == null) {
            tools.setRawRef(null);
        } else {
            AgentLlmProperties.ToolRawRef rawRef = tools.getRawRef();
            if (rawRef.getTtlHours() == null) {
                rawRef.setTtlHours(12);
            }
        }
    }
}
