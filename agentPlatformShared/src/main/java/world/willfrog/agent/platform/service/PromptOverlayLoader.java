package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.prompt.FrozenPromptOverlay;
import world.willfrog.alphafrogmicro.common.config.ConfigLoadStateReporter;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalCachePaths;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalConfigWrittenEvent;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Prompt 运行时覆盖层加载器。
 *
 * <p>Nacos 推送的 {@code agent-prompt-overlay.json} 通过此组件生效：
 * 配置中心把覆盖文档写入进程内内存快照，本组件消费快照后交给
 * {@link PromptAuthority#applyOverlay} 叠加成生效版本，全程不需要重启服务。
 * 指纹与叠加基准来自进程默认集合，不来自仓库批次清单。
 * 内存快照才是生效来源；本地文件只是磁盘缓存。</p>
 *
 * <h2>覆盖文档格式（formatVersion 1）</h2>
 * <pre>{@code
 * {
 *   "formatVersion": 1,
 *   "baseBundleDigest": "sha256:...",     // 可选，编辑时基于的默认版本指纹，仅作溯源
 *   "prompts": { "<字段名>": "<完整正文>" },          // 可选，字段名必须在权威词表内
 *   "toolDescriptions": { "<工具名>": "<完整正文>" }   // 可选，工具名必须已在索引登记
 * }
 * }</pre>
 * <p>版本指纹沿用权威体系的整体摘要：叠加后重算，与默认版本指纹可直接比对；
 * Nacos 自身的版本号只是传输元数据。文档缺失、为空或任一加载校验不过时，
 * 保持当前生效版本不变；内存快照或本地文件被删除视为覆盖撤下，回落进程默认集合。
 * 内容未变时仍用已加载的原始字节续期副本状态，不读磁盘。</p>
 *
 * <p>解析走 {@code JsonNode} 字面量键，不绑定 POJO 字段名。应用 ObjectMapper
 * 即使被改成 SNAKE_CASE，也不影响 {@code formatVersion} 这类键。</p>
 *
 * @see PromptAuthority 权威默认版本与覆盖叠加
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PromptOverlayLoader implements ApplicationListener<NacosLocalConfigWrittenEvent> {

    static final String DATA_ID = "agent-prompt-overlay.json";
    private static final int SUPPORTED_FORMAT_VERSION = 1;

    private final ObjectMapper objectMapper;

    @Value("${agent.llm.prompt-overlay-file:}")
    private String overlayFile;

    @Value("${spring.application.name:agent-platform}")
    private String serviceName;

    @Value("${spring.application.instance-id:${HOSTNAME:unknown}}")
    private String instanceId;

    @Value("${AF_LANE_TRAFFIC_SCOPE_ID:}")
    private String laneTrafficScopeId;

    @Value("${alphafrog.config.nacos.enabled:false}")
    private boolean nacosEnabled;

    @Value("${AF_CONFIG_NACOS_PROMPT_OVERLAY_DATA_ID:" + DATA_ID + "}")
    private String dataId = DATA_ID;

    @Autowired(required = false)
    private StringRedisTemplate redisTemplate;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private NacosMemoryConfigs nacosMemoryConfigs;

    private final Object reloadLock = new Object();
    private volatile String loadedPath = "";
    private volatile long loadedLastModified = Long.MIN_VALUE;
    private volatile byte[] loadedBytes = new byte[0];
    /** 上一次解析尝试（无论成败）针对的文件状态：文件没变就不重复解析，坏文档不会每个轮询周期刷一次拒绝日志。 */
    private volatile String attemptedPath = "";
    private volatile long attemptedLastModified = Long.MIN_VALUE;
    private final AtomicLong overlayReloadFailureCount = new AtomicLong();
    private final AtomicInteger overlayRevision = new AtomicInteger();
    private volatile Map<String, String> appliedPrompts = Map.of();
    private volatile String appliedOverlayJson = "";
    private volatile OverlayState state = OverlayState.defaultVersion();

    /** 当前覆盖生效状态，供审计与运维查询；默认版本状态表示覆盖未生效。 */
    public record OverlayState(
            boolean applied,
            String effectiveBundleDigest,
            String baseBundleDigest,
            int promptEntries,
            int toolDescriptionEntries,
            Instant appliedAt) {
        static OverlayState defaultVersion() {
            return new OverlayState(false, "", "", 0, 0, null);
        }
    }

    @PostConstruct
    public void load() {
        requireMemoryConfigsWhenNacosEnabled();
        if (tryApplyMemory()) {
            return;
        }
        reloadIfNeeded(true);
    }

    @Scheduled(fixedDelayString = "${agent.llm.prompt-overlay-refresh-interval-ms:10000}")
    public void refresh() {
        if (tryApplyMemory()) {
            return;
        }
        if (nacosEnabled) {
            fallBackToDefaultIfApplied();
        }
    }

    @PreDestroy
    void clearReportedState() {
        ConfigLoadStateReporter.clear(redisTemplate, serviceName, instanceId, resolvedDataId());
    }

    public FrozenPromptOverlay snapshotForRun(String environment, String scopeInstanceId) {
        return FrozenPromptOverlay.capture(
                overlayRevision.get(), appliedOverlayJson, environment, scopeInstanceId, appliedPrompts);
    }

    int overlayRevision() {
        return overlayRevision.get();
    }

    @Override
    public void onApplicationEvent(NacosLocalConfigWrittenEvent event) {
        if (event != null && resolvedDataId().equals(event.getDataId()) && nacosMemoryConfigs != null) {
            if (tryApplyMemory()) {
                return;
            }
            fallBackToDefaultIfApplied();
            return;
        }
        applyNacosWrittenFile(event == null ? null : event.getTargetFile());
    }

    /**
     * Nacos 已经把覆盖文档写进 {@code targetFile}。路径对得上才重读，避免泳道吃到主环境那份未加前缀的缓存。
     */
    public void applyNacosWrittenFile(String targetFile) {
        if (targetFile == null || targetFile.isBlank()) {
            return;
        }
        String file = resolvedOverlayFile();
        if (file.isEmpty()) {
            return;
        }
        Path configured = Paths.get(file).toAbsolutePath().normalize();
        Path written = Paths.get(targetFile).toAbsolutePath().normalize();
        if (!configured.equals(written)) {
            return;
        }
        reloadIfNeeded(true);
    }

    public OverlayState current() {
        return state;
    }

    long overlayReloadFailureCount() {
        return overlayReloadFailureCount.get();
    }

    private String resolvedOverlayFile() {
        return NacosLocalCachePaths.isolate(overlayFile == null ? "" : overlayFile.trim(), laneTrafficScopeId);
    }

    private String resolvedDataId() {
        return dataId == null || dataId.isBlank() ? DATA_ID : dataId;
    }

    /** 内存来源在状态键里的路径标识；内存分支没有磁盘路径可用。 */
    private String memoryPathIdentifier() {
        return "nacos-memory:" + resolvedDataId();
    }

    private void requireMemoryConfigsWhenNacosEnabled() {
        if (nacosEnabled && nacosMemoryConfigs == null) {
            throw new IllegalStateException(
                    "alphafrog.config.nacos.enabled=true 时必须注入 NacosMemoryConfigs，禁止回落读盘");
        }
    }

    private boolean tryApplyMemory() {
        if (nacosMemoryConfigs == null) {
            return false;
        }
        Optional<byte[]> memory = nacosMemoryConfigs.get(resolvedDataId());
        if (memory.isEmpty()) {
            return false;
        }
        applyMemoryBytes(memory.get());
        return true;
    }

    private void reloadIfNeeded(boolean force) {
        String file = resolvedOverlayFile();
        if (file.isEmpty()) {
            return;
        }
        Path path = Paths.get(file).toAbsolutePath().normalize();
        synchronized (reloadLock) {
            if (!Files.exists(path)) {
                boolean wasApplied = state.applied();
                clearOverlayStateUnlocked();
                if (wasApplied) {
                    log.warn("Prompt overlay file disappeared; fell back to default prompts: {}", path);
                }
                return;
            }
            try {
                long currentModified = Files.getLastModifiedTime(path).toMillis();
                boolean unchanged = path.toString().equals(loadedPath) && currentModified == loadedLastModified;
                boolean alreadyAttempted = path.toString().equals(attemptedPath) && currentModified == attemptedLastModified;
                if (!force && (unchanged || alreadyAttempted)) {
                    return;
                }
                attemptedPath = path.toString();
                attemptedLastModified = currentModified;
                byte[] bytes = Files.readAllBytes(path);
                OverlayDocument document = parse(bytes);
                PromptAuthority authority = PromptAuthority.shared();
                ensureProcessDefaultBase(authority);
                warnOnBaseDrift(document.baseBundleDigest, authority);
                applyOverlayDocument(document, bytes, authority);
                loadedPath = path.toString();
                loadedLastModified = currentModified;
                state = new OverlayState(
                        !document.prompts().isEmpty() || !document.toolDescriptions().isEmpty(),
                        authority.bundleDigest(),
                        authority.baseBundleDigest(),
                        document.prompts().size(),
                        document.toolDescriptions().size(),
                        Instant.now());
                reportState(bytes);
                if (state.applied()) {
                    log.info("Applied prompt overlay from {}: promptEntries={} toolDescriptionEntries={} effectiveDigest={}",
                            path, document.prompts().size(), document.toolDescriptions().size(),
                            state.effectiveBundleDigest());
                } else {
                    log.info("Prompt overlay document has no entries; effective version stays default: {}", path);
                }
            } catch (PromptConfigurationException e) {
                markReloadFailure(e.reason());
                log.error("Rejected prompt overlay from {}; retaining current effective prompts: {}",
                        path, e.getMessage());
            } catch (IOException e) {
                markReloadFailure("overlay_read_failed");
                log.error("Failed to read prompt overlay from {}", path, e);
            }
        }
    }

    private void applyMemoryBytes(byte[] bytes) {
        synchronized (reloadLock) {
            if (Arrays.equals(loadedBytes, bytes)) {
                // 内容没变时也要把来源路径改回内存标识：此前可能刚从文件分支加载过同一份字节，
                // 否则状态键会继续上报上一次的文件路径。
                loadedPath = memoryPathIdentifier();
                reportState(loadedBytes);
                return;
            }
            try {
                OverlayDocument document = parse(bytes);
                PromptAuthority authority = PromptAuthority.shared();
                ensureProcessDefaultBase(authority);
                warnOnBaseDrift(document.baseBundleDigest, authority);
                applyOverlayDocument(document, bytes, authority);
                state = new OverlayState(
                        !document.prompts().isEmpty() || !document.toolDescriptions().isEmpty(),
                        authority.bundleDigest(),
                        authority.baseBundleDigest(),
                        document.prompts().size(),
                        document.toolDescriptions().size(),
                        Instant.now());
                // 内存分支没有磁盘路径；上报内存来源标识，避免状态键沿用上一次文件路径或空串。
                loadedPath = memoryPathIdentifier();
                reportState(bytes);
                if (state.applied()) {
                    log.info("Applied prompt overlay from memory: promptEntries={} toolDescriptionEntries={} effectiveDigest={}",
                            document.prompts().size(), document.toolDescriptions().size(),
                            state.effectiveBundleDigest());
                }
            } catch (PromptConfigurationException e) {
                markReloadFailure(e.reason());
                log.error("Rejected in-memory prompt overlay; retaining current effective prompts: {}",
                        e.getMessage());
            } catch (IOException e) {
                markReloadFailure("overlay_read_failed");
                log.error("Failed to parse in-memory prompt overlay", e);
            }
        }
    }

    /**
     * 覆盖叠加的基线是进程默认集合。默认集合尚未读到时拒绝本次覆盖，
     * 保留上一次成功结果；从未成功过则新根运行按覆盖无法确认失败。
     */
    private void ensureProcessDefaultBase(PromptAuthority authority) {
        if (authority.hasLoadedBase()) {
            return;
        }
        try {
            ProcessDefaultPromptCatalog.ensureBaseLoaded();
        } catch (RuntimeException failure) {
            throw new PromptConfigurationException(
                    "prompt_source_missing",
                    "覆盖叠加缺少进程默认集合");
        }
    }

    private void applyOverlayDocument(OverlayDocument document, byte[] bytes, PromptAuthority authority) {
        authority.applyOverlay(document.prompts(), document.toolDescriptions());
        loadedBytes = Arrays.copyOf(bytes, bytes.length);
        if (!document.prompts().isEmpty() || !document.toolDescriptions().isEmpty()) {
            overlayRevision.incrementAndGet();
            appliedPrompts = Map.copyOf(document.prompts());
            appliedOverlayJson = new String(bytes, StandardCharsets.UTF_8);
        } else {
            appliedPrompts = Map.of();
            appliedOverlayJson = "";
        }
    }

    private OverlayDocument parse(byte[] bytes) throws IOException {
        JsonNode root;
        try {
            root = objectMapper.readTree(new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new PromptConfigurationException("overlay_parse_failed", "覆盖文档不是合法 JSON: " + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new PromptConfigurationException("overlay_parse_failed", "覆盖文档必须是 JSON 对象");
        }
        if (root.path("formatVersion").asInt(-1) != SUPPORTED_FORMAT_VERSION) {
            throw new PromptConfigurationException(
                    "overlay_format_version_unsupported",
                    "覆盖文档 formatVersion 必须是 " + SUPPORTED_FORMAT_VERSION);
        }
        root.fieldNames().forEachRemaining(field -> {
            if (!"formatVersion".equals(field) && !"baseBundleDigest".equals(field)
                    && !"prompts".equals(field) && !"toolDescriptions".equals(field)) {
                throw new PromptConfigurationException("overlay_unknown_field", "覆盖文档含未知顶层字段: " + field);
            }
        });
        JsonNode baseDigestNode = root.path("baseBundleDigest");
        String baseBundleDigest = baseDigestNode.isTextual() ? baseDigestNode.asText() : null;
        return new OverlayDocument(baseBundleDigest, readEntries(root, "prompts"), readEntries(root, "toolDescriptions"));
    }

    private Map<String, String> readEntries(JsonNode root, String field) {
        JsonNode node = root.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new PromptConfigurationException("overlay_parse_failed", "覆盖文档的 " + field + " 必须是对象");
        }
        Map<String, String> entries = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value == null || !value.isTextual()) {
                throw new PromptConfigurationException(
                        "overlay_parse_failed", "覆盖文档 " + field + "." + entry.getKey() + " 的值必须是字符串");
            }
            entries.put(entry.getKey(), value.asText());
        });
        return entries;
    }

    private void warnOnBaseDrift(String baseBundleDigest, PromptAuthority authority) {
        if (baseBundleDigest == null || baseBundleDigest.isBlank()) {
            return;
        }
        if (!baseBundleDigest.equals(authority.baseBundleDigest())) {
            log.warn("Prompt overlay was authored against a different default bundle: overlayBase={} currentBase={}",
                    baseBundleDigest, authority.baseBundleDigest());
        }
    }

    private void markReloadFailure(String reason) {
        overlayReloadFailureCount.incrementAndGet();
        if (meterRegistry != null) {
            Counter.builder("agent.prompt.overlay.reload.failures")
                    .description("被拒绝的 Prompt 覆盖刷新次数")
                    .tag("reason", reason == null || reason.isBlank() ? "unknown" : reason)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private void reportState(byte[] contentBytes) {
        ConfigLoadStateReporter.report(redisTemplate, serviceName, instanceId,
                resolvedDataId(), loadedPath, contentBytes);
    }

    /**
     * 内存快照里已经没有这份 dataId，且当前覆盖仍在生效时，回落到进程默认集合。
     * 在途运行持有的 {@link FrozenPromptOverlay} 不受影响。
     */
    private void fallBackToDefaultIfApplied() {
        synchronized (reloadLock) {
            if (nacosMemoryConfigs != null && nacosMemoryConfigs.get(resolvedDataId()).isPresent()) {
                return;
            }
            if (!state.applied()) {
                return;
            }
            clearOverlayStateUnlocked();
            log.warn("Prompt overlay memory snapshot disappeared; fell back to default prompts");
        }
    }

    private void clearOverlayStateUnlocked() {
        PromptAuthority authority = PromptAuthority.shared();
        if (authority.hasLoadedBase()) {
            authority.clearOverlay();
        }
        loadedPath = "";
        loadedLastModified = Long.MIN_VALUE;
        loadedBytes = new byte[0];
        attemptedPath = "";
        attemptedLastModified = Long.MIN_VALUE;
        appliedPrompts = Map.of();
        appliedOverlayJson = "";
        overlayRevision.set(0);
        state = OverlayState.defaultVersion();
        ConfigLoadStateReporter.clear(redisTemplate, serviceName, instanceId, resolvedDataId());
    }

    /** 解析后的覆盖文档：两组条目加可选的溯源指纹。 */
    private record OverlayDocument(
            String baseBundleDigest,
            Map<String, String> prompts,
            Map<String, String> toolDescriptions) {

        OverlayDocument(Map<String, String> prompts, Map<String, String> toolDescriptions) {
            this(null, prompts, toolDescriptions);
        }
    }
}
