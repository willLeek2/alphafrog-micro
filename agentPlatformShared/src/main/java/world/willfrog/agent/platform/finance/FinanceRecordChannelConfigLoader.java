package world.willfrog.agent.platform.finance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalCachePaths;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalConfigWrittenEvent;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Loads Nacos-written JSON over application defaults, then clamps every value to code ceilings. */
@Component
@Slf4j
public class FinanceRecordChannelConfigLoader implements ApplicationListener<NacosLocalConfigWrittenEvent> {

    static final String DATA_ID = "finance-record-channel.json";

    private final ObjectMapper objectMapper;
    private final FinanceRecordChannelProperties defaults;
    private volatile Snapshot current;
    private volatile String loadedPath = "";
    private volatile long loadedLastModified = Long.MIN_VALUE;
    private volatile byte[] loadedSourceBytes = new byte[0];

    @Value("${AF_LANE_TRAFFIC_SCOPE_ID:}")
    private String laneTrafficScopeId;

    @Value("${alphafrog.config.nacos.enabled:false}")
    private boolean nacosEnabled;

    @Value("${AF_CONFIG_NACOS_FINANCE_RECORD_DATA_ID:" + DATA_ID + "}")
    private String dataId = DATA_ID;

    @Autowired(required = false)
    private NacosMemoryConfigs nacosMemoryConfigs;

    /**
     * Nacos 缓存文件是 camelCase。解析动态文件时用这份 mapper，不跟应用里可能被改成
     * SNAKE_CASE 的 ObjectMapper 走同一套命名。冻结快照仍用注入 mapper 读写，两边都是本服务写出的 JSON。
     */
    private volatile ObjectMapper fileMapper;
    private final Object fileMapperLock = new Object();

    public FinanceRecordChannelConfigLoader(
            ObjectMapper objectMapper,
            FinanceRecordChannelProperties defaults) {
        this.objectMapper = objectMapper;
        this.defaults = defaults;
        this.current = sanitize(null, "application-defaults");
    }

    @PostConstruct
    public void load() {
        requireMemoryConfigsWhenNacosEnabled();
        if (tryApplyMemory(true)) {
            return;
        }
        reloadIfNeeded(true);
    }

    @Scheduled(fixedDelayString = "${agent.finance-record-channel.config-refresh-interval-ms:10000}")
    public void refresh() {
        if (tryApplyMemory(false)) {
            return;
        }
        reloadIfNeeded(false);
    }

    @Override
    public void onApplicationEvent(NacosLocalConfigWrittenEvent event) {
        if (event != null && resolvedDataId().equals(event.getDataId()) && tryApplyMemory(true)) {
            return;
        }
        applyNacosWrittenFile(event == null ? null : event.getTargetFile());
    }

    /**
     * Nacos 已经把生效内容写进 {@code targetFile}。路径对得上才重读，避免泳道吃到主环境那份未加前缀的缓存。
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
    }

    public Snapshot current() {
        return current;
    }

    public String frozenSnapshotJson() {
        try {
            Snapshot snapshot = current;
            MapPayload payload = new MapPayload();
            payload.effectiveFinanceRecordConfig = new EffectiveConfig(snapshot.limits());
            payload.targetEnvironment = snapshot.targetEnvironment();
            payload.sourceRevision = snapshot.sourceRevision();
            payload.limitsClamped = snapshot.limitsClamped();
            return objectMapper.writeValueAsString(payload);
        } catch (Exception exception) {
            throw new FinanceRecordProcessingException(
                    "FINANCE_RECORD_CONFIG_SNAPSHOT_FAILED",
                    "Unable to serialize frozen finance record config", exception);
        }
    }

    public FinanceRecordChannelLimits parseFrozenLimits(String json) {
        return parseFrozenSnapshot(json).limits();
    }

    /**
     * Restores the complete immutable snapshot stored on a run/tool-job anchor.
     * Terminal processing must not combine frozen limits with a later live target-environment config.
     */
    public Snapshot parseFrozenSnapshot(String json) {
        try {
            MapPayload payload = objectMapper.readValue(json, MapPayload.class);
            if (payload.effectiveFinanceRecordConfig == null) {
                throw new IllegalArgumentException("effectiveFinanceRecordConfig is required");
            }
            FinanceRecordChannelLimits limits = payload.effectiveFinanceRecordConfig.toLimits();
            FinanceEnvironmentFact targetEnvironment = payload.targetEnvironment;
            if (!limits.targetEnvironmentId().isBlank() && targetEnvironment == null) {
                throw new IllegalArgumentException(
                        "targetEnvironment is required when targetEnvironmentId is configured");
            }
            if (targetEnvironment != null
                    && !limits.targetEnvironmentId().equals(targetEnvironment.environmentId())) {
                throw new IllegalArgumentException(
                        "targetEnvironment.environmentId must match targetEnvironmentId");
            }
            if (targetEnvironment != null) {
                validateTargetEnvironmentFact(targetEnvironment);
            }
            return new Snapshot(
                    limits,
                    targetEnvironment,
                    trim(payload.sourceRevision),
                    Boolean.TRUE.equals(payload.limitsClamped));
        } catch (Exception exception) {
            throw new FinanceRecordProcessingException(
                    "FINANCE_RECORD_CONFIG_SNAPSHOT_INVALID",
                    "Unable to parse frozen finance record config", exception);
        }
    }

    private String resolvedConfigFile() {
        return NacosLocalCachePaths.isolate(trim(defaults.getConfigFile()), laneTrafficScopeId);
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

    private ObjectMapper fileMapper() {
        ObjectMapper cached = fileMapper;
        if (cached != null) {
            return cached;
        }
        synchronized (fileMapperLock) {
            if (fileMapper == null) {
                ObjectMapper copy = objectMapper.copy();
                copy.setPropertyNamingStrategy(PropertyNamingStrategies.LOWER_CAMEL_CASE);
                fileMapper = copy;
            }
            return fileMapper;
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
        byte[] bytes = payload.get();
        if (!force && Arrays.equals(bytes, loadedSourceBytes) && current != null) {
            return true;
        }
        try {
            DynamicConfig dynamic = fileMapper().readValue(bytes, DynamicConfig.class);
            validateDynamic(dynamic);
            current = sanitize(dynamic, "sha256:" + FinanceRecordDecoder.sha256Hex(bytes));
            loadedPath = "nacos-memory:" + resolvedDataId();
            loadedLastModified = Long.MIN_VALUE;
            loadedSourceBytes = bytes;
            log.info("Loaded finance record channel config from memory (enabled={}, limitsClamped={})",
                    current.limits().enabled(), current.limitsClamped());
        } catch (Exception exception) {
            log.error("Failed to load finance record channel config from memory; keeping last valid snapshot",
                    exception);
        }
        return true;
    }

    void reloadIfNeeded(boolean force) {
        String configured = resolvedConfigFile();
        if (configured.isEmpty()) {
            current = sanitize(null, "application-defaults");
            return;
        }
        Path path = Paths.get(configured).toAbsolutePath().normalize();
        if (!Files.exists(path)) {
            log.warn("Finance record config file not found; keeping last valid snapshot: {}", path);
            return;
        }
        try {
            long modified = Files.getLastModifiedTime(path).toMillis();
            if (!force && path.toString().equals(loadedPath) && modified == loadedLastModified) {
                return;
            }
            byte[] bytes = Files.readAllBytes(path);
            DynamicConfig dynamic = fileMapper().readValue(bytes, DynamicConfig.class);
            validateDynamic(dynamic);
            current = sanitize(dynamic, "sha256:" + FinanceRecordDecoder.sha256Hex(bytes));
            loadedPath = path.toString();
            loadedLastModified = modified;
            loadedSourceBytes = bytes;
            log.info("Loaded finance record channel config from {} (enabled={}, limitsClamped={})",
                    path, current.limits().enabled(), current.limitsClamped());
        } catch (Exception exception) {
            log.error("Failed to load finance record channel config; keeping last valid snapshot: {}", path, exception);
        }
    }

    private Snapshot sanitize(DynamicConfig dynamic, String sourceRevision) {
        boolean enabled = dynamic != null && dynamic.enabled != null
                ? dynamic.enabled : defaults.isEnabled();
        Clamp count = clamp(firstPositive(dynamic == null ? null : dynamic.recordCountMax,
                defaults.getRecordCountMax()), FinanceRecordChannelProperties.HARD_RECORD_COUNT_MAX);
        Clamp record = clamp(firstPositive(dynamic == null ? null : dynamic.recordMaxBytes,
                defaults.getRecordMaxBytes()), FinanceRecordChannelProperties.HARD_RECORD_MAX_BYTES);
        Clamp channel = clamp(firstPositive(dynamic == null ? null : dynamic.recordChannelMaxBytes,
                defaults.getRecordChannelMaxBytes()), FinanceRecordChannelProperties.HARD_RECORD_CHANNEL_MAX_BYTES);
        Clamp stdout = clamp(firstPositive(dynamic == null ? null : dynamic.stdoutMaxBytes,
                defaults.getStdoutMaxBytes()), FinanceRecordChannelProperties.HARD_STDOUT_MAX_BYTES);
        Clamp stderr = clamp(firstPositive(dynamic == null ? null : dynamic.stderrMaxBytes,
                defaults.getStderrMaxBytes()), FinanceRecordChannelProperties.HARD_STDERR_MAX_BYTES);

        FinanceRecordChannelProperties.TargetEnvironment sourceEnvironment = dynamic != null
                && dynamic.targetEnvironment != null
                ? dynamic.targetEnvironment : defaults.getTargetEnvironment();
        FinanceEnvironmentFact environment = toFact(sourceEnvironment);
        FinanceRecordChannelLimits limits = new FinanceRecordChannelLimits(
                enabled, count.value, record.value, channel.value, stdout.value, stderr.value,
                environment == null ? "" : environment.environmentId());
        boolean clamped = count.clamped || record.clamped || channel.clamped
                || stdout.clamped || stderr.clamped;
        return new Snapshot(limits, environment, sourceRevision, clamped);
    }

    /**
     * Dynamic configuration is an atomic last-known-good document. Supplying one invalid
     * limit or a partial target environment must reject the whole revision instead of mixing
     * that revision with application defaults and presenting the hybrid as a valid snapshot.
     */
    private static void validateDynamic(DynamicConfig dynamic) {
        if (dynamic == null) {
            throw new IllegalArgumentException("dynamic finance record config is required");
        }
        requirePositiveWhenPresent(dynamic.recordCountMax, "recordCountMax");
        requirePositiveWhenPresent(dynamic.recordMaxBytes, "recordMaxBytes");
        requirePositiveWhenPresent(dynamic.recordChannelMaxBytes, "recordChannelMaxBytes");
        requirePositiveWhenPresent(dynamic.stdoutMaxBytes, "stdoutMaxBytes");
        requirePositiveWhenPresent(dynamic.stderrMaxBytes, "stderrMaxBytes");

        FinanceRecordChannelProperties.TargetEnvironment environment = dynamic.targetEnvironment;
        if (environment == null) {
            return;
        }
        requireNonBlank(environment.getEnvironmentId(), "targetEnvironment.environmentId");
        requireNonBlank(environment.getImageDigest(), "targetEnvironment.imageDigest");
        requireNonBlank(environment.getLibrarySetDigest(), "targetEnvironment.librarySetDigest");
        List<FinanceRecordChannelProperties.PackageApi> packages = environment.getPackageApis();
        if (packages == null || packages.isEmpty()) {
            throw new IllegalArgumentException("targetEnvironment.packageApis is required");
        }
        boolean financePackageFound = false;
        for (FinanceRecordChannelProperties.PackageApi item : packages) {
            if (item == null) {
                throw new IllegalArgumentException("targetEnvironment.packageApis contains null");
            }
            requireNonBlank(item.getName(), "targetEnvironment.packageApis.name");
            requireNonBlank(item.getVersion(), "targetEnvironment.packageApis.version");
            requireNonBlank(item.getApiVersion(), "targetEnvironment.packageApis.apiVersion");
            if ("alphafrog_finance".equals(trim(item.getName()))) {
                financePackageFound = true;
            }
        }
        if (!financePackageFound) {
            throw new IllegalArgumentException(
                    "targetEnvironment.packageApis must contain alphafrog_finance");
        }
    }

    private static void requirePositiveWhenPresent(Integer value, String name) {
        if (value != null && value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    private static void requireNonBlank(String value, String name) {
        if (trim(value).isEmpty()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
    }

    private static FinanceEnvironmentFact toFact(
            FinanceRecordChannelProperties.TargetEnvironment source) {
        if (source == null || isEmptyTargetEnvironment(source)) {
            return null;
        }
        List<FinanceEnvironmentFact.PackageApi> packageApis = new ArrayList<>();
        if (source.getPackageApis() != null) {
            for (FinanceRecordChannelProperties.PackageApi item : source.getPackageApis()) {
                if (item != null) {
                    packageApis.add(new FinanceEnvironmentFact.PackageApi(
                            item.getName(), item.getVersion(), item.getApiVersion()));
                }
            }
        }
        FinanceEnvironmentFact fact = new FinanceEnvironmentFact(
                source.getEnvironmentId(), source.getImageDigest(), source.getLibrarySetDigest(),
                packageApis, true);
        validateTargetEnvironmentFact(fact);
        return fact;
    }

    private static boolean isEmptyTargetEnvironment(
            FinanceRecordChannelProperties.TargetEnvironment source) {
        return trim(source.getEnvironmentId()).isEmpty()
                && trim(source.getImageDigest()).isEmpty()
                && trim(source.getLibrarySetDigest()).isEmpty()
                && (source.getPackageApis() == null || source.getPackageApis().isEmpty());
    }

    /**
     * A target environment is an atomic trusted fact, both when it comes from application
     * defaults and when it is restored from a durable frozen snapshot. Dynamic-file validation
     * alone is insufficient because neither of those two paths is guaranteed to pass through it.
     */
    private static void validateTargetEnvironmentFact(FinanceEnvironmentFact environment) {
        requireNonBlank(environment.environmentId(), "targetEnvironment.environmentId");
        requireNonBlank(environment.imageDigest(), "targetEnvironment.imageDigest");
        requireNonBlank(environment.librarySetDigest(), "targetEnvironment.librarySetDigest");
        if (!environment.inventoryComplete()) {
            throw new IllegalArgumentException("targetEnvironment.inventoryComplete must be true");
        }
        if (environment.packageApis().isEmpty()) {
            throw new IllegalArgumentException("targetEnvironment.packageApis is required");
        }
        Set<String> packageNames = new HashSet<>();
        boolean financePackageFound = false;
        for (FinanceEnvironmentFact.PackageApi item : environment.packageApis()) {
            if (item == null) {
                throw new IllegalArgumentException("targetEnvironment.packageApis contains null");
            }
            requireNonBlank(item.name(), "targetEnvironment.packageApis.name");
            requireNonBlank(item.version(), "targetEnvironment.packageApis.version");
            requireNonBlank(item.apiVersion(), "targetEnvironment.packageApis.apiVersion");
            if (!packageNames.add(item.name())) {
                throw new IllegalArgumentException(
                        "targetEnvironment.packageApis contains duplicate package: " + item.name());
            }
            if ("alphafrog_finance".equals(item.name())) {
                financePackageFound = true;
            }
        }
        if (!financePackageFound) {
            throw new IllegalArgumentException(
                    "targetEnvironment.packageApis must contain alphafrog_finance");
        }
    }

    private static int firstPositive(Integer override, int fallback) {
        return override != null && override > 0 ? override : Math.max(1, fallback);
    }

    private static Clamp clamp(int value, int hardLimit) {
        return new Clamp(Math.min(value, hardLimit), value > hardLimit);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    public record Snapshot(
            FinanceRecordChannelLimits limits,
            FinanceEnvironmentFact targetEnvironment,
            String sourceRevision,
            boolean limitsClamped) {
    }

    private record Clamp(int value, boolean clamped) {}

    static class DynamicConfig {
        public Boolean enabled;
        public Integer recordCountMax;
        public Integer recordMaxBytes;
        public Integer recordChannelMaxBytes;
        public Integer stdoutMaxBytes;
        public Integer stderrMaxBytes;
        public FinanceRecordChannelProperties.TargetEnvironment targetEnvironment;
    }

    static class MapPayload {
        public EffectiveConfig effectiveFinanceRecordConfig;
        public FinanceEnvironmentFact targetEnvironment;
        public String sourceRevision;
        public Boolean limitsClamped;
    }

    static class EffectiveConfig {
        public Boolean enabled;
        public Integer recordCountMax;
        public Integer recordMaxBytes;
        public Integer recordChannelMaxBytes;
        public Integer stdoutMaxBytes;
        public Integer stderrMaxBytes;
        public String targetEnvironmentId;

        EffectiveConfig() {}

        EffectiveConfig(FinanceRecordChannelLimits limits) {
            enabled = limits.enabled();
            recordCountMax = limits.recordCountMax();
            recordMaxBytes = limits.recordMaxBytes();
            recordChannelMaxBytes = limits.recordChannelMaxBytes();
            stdoutMaxBytes = limits.stdoutMaxBytes();
            stderrMaxBytes = limits.stderrMaxBytes();
            targetEnvironmentId = limits.targetEnvironmentId();
        }

        FinanceRecordChannelLimits toLimits() {
            return new FinanceRecordChannelLimits(
                    Boolean.TRUE.equals(enabled),
                    requiredAtMost(recordCountMax, "recordCountMax",
                            FinanceRecordChannelProperties.HARD_RECORD_COUNT_MAX),
                    requiredAtMost(recordMaxBytes, "recordMaxBytes",
                            FinanceRecordChannelProperties.HARD_RECORD_MAX_BYTES),
                    requiredAtMost(recordChannelMaxBytes, "recordChannelMaxBytes",
                            FinanceRecordChannelProperties.HARD_RECORD_CHANNEL_MAX_BYTES),
                    requiredAtMost(stdoutMaxBytes, "stdoutMaxBytes",
                            FinanceRecordChannelProperties.HARD_STDOUT_MAX_BYTES),
                    requiredAtMost(stderrMaxBytes, "stderrMaxBytes",
                            FinanceRecordChannelProperties.HARD_STDERR_MAX_BYTES),
                    targetEnvironmentId);
        }

        private static int requiredAtMost(Integer value, String name, int hardMaximum) {
            if (value == null || value <= 0) {
                throw new IllegalArgumentException(name + " must be positive");
            }
            if (value > hardMaximum) {
                throw new IllegalArgumentException(name + " exceeds the code hard maximum");
            }
            return value;
        }
    }
}
