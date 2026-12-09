package world.willfrog.agentlangchain.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentLlmSnapshotAppliedEvent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 合并本地热配置和自适应 core 覆盖，产出调度器每次准入使用的限制快照。
 *
 * <p>启动时的 hardLimits 仍作为缺省回落与健康读数对照，运行期 current 可以超过这组启动值。
 * 物理运行池 {@code agentLangchainRunTaskExecutor} 的 queueCapacity 保持 0；扩容先提高上限再提高
 * 核心数，缩容先降核心数再降上限。</p>
 */
@Component
@Slf4j
public class LangchainRunExecutorLimitsResolver {

    private final AgentLlmLocalConfigLoader configLoader;
    private final LangchainRunExecutorLimits hardLimits;
    /** null 表示不用自适应覆盖；volatile 保证调度线程立即看到控制器的新值。 */
    private volatile Integer adaptiveCoreOverride;
    private final ObjectProvider<ThreadPoolTaskExecutor> physicalPool;
    private final Object physicalPoolLock = new Object();

    public LangchainRunExecutorLimitsResolver(
            @Value("${agent.langchain.run.executor.core-pool-size:4}") int defaultCorePoolSize,
            @Value("${agent.langchain.run.executor.max-pool-size:8}") int defaultMaxPoolSize,
            @Value("${agent.langchain.run.executor.queue-capacity:50}") int defaultQueueCapacity,
            @Value("${agent.langchain.run.executor.thread-name-prefix:agent-langchain-run-}") String defaultThreadNamePrefix,
            AgentLlmLocalConfigLoader configLoader) {
        this(defaultCorePoolSize, defaultMaxPoolSize, defaultQueueCapacity, defaultThreadNamePrefix,
                configLoader, null);
    }

    @Autowired
    public LangchainRunExecutorLimitsResolver(
            @Value("${agent.langchain.run.executor.core-pool-size:4}") int defaultCorePoolSize,
            @Value("${agent.langchain.run.executor.max-pool-size:8}") int defaultMaxPoolSize,
            @Value("${agent.langchain.run.executor.queue-capacity:50}") int defaultQueueCapacity,
            @Value("${agent.langchain.run.executor.thread-name-prefix:agent-langchain-run-}") String defaultThreadNamePrefix,
            AgentLlmLocalConfigLoader configLoader,
            @Qualifier("agentLangchainRunTaskExecutor")
            ObjectProvider<ThreadPoolTaskExecutor> physicalPool) {
        this.configLoader = configLoader;
        this.physicalPool = physicalPool;
        AgentLlmProperties.ExecutorConfig executorConfig = configLoader.current()
                .map(AgentLlmProperties::getExecutor)
                .orElse(null);
        this.hardLimits = resolveHardLimits(
                executorConfig,
                defaultCorePoolSize,
                defaultMaxPoolSize,
                defaultQueueCapacity,
                defaultThreadNamePrefix);
        log.info("Langchain run hard executor limits initialized: {}", hardLimits.summary());
    }

    public LangchainRunExecutorLimits hardLimits() {
        return hardLimits;
    }

    public LangchainRunExecutorLimits currentLimits() {
        AgentLlmProperties.ExecutorConfig executorConfig = configLoader.current()
                .map(AgentLlmProperties::getExecutor)
                .orElse(null);
        AgentLlmProperties.ExecutorConfig currentConfig = null;
        if (executorConfig != null && executorConfig.getParallel() != null) {
            currentConfig = executorConfig.getParallel().getCurrent();
            if (currentConfig == null) {
                return applyOverrideIfSet(hardLimits);
            }
        }
        if (currentConfig == null) {
            currentConfig = executorConfig;
        }
        return applyOverrideIfSet(normalizeCurrent(currentConfig));
    }

    private LangchainRunExecutorLimits applyOverrideIfSet(LangchainRunExecutorLimits base) {
        Integer override = adaptiveCoreOverride;
        if (override == null) {
            return base;
        }
        int core = Math.max(1, Math.min(override, base.getMaxPoolSize()));
        return new LangchainRunExecutorLimits(core, base.getMaxPoolSize(), base.getQueueCapacity(),
                base.getThreadNamePrefix());
    }

    /**
     * 暴露启动 hard 与当前配置 requested 之间的差距，供 health/snapshot 端点查询。
     *
     * <p>单次读取热配置，同时计算 requested 与 effective，避免快照中
     * A 版本的 requested 与 B 版本的 effective 拼在一起。</p>
     *
     * <p>restartRequired 只由 threadNamePrefix 变化决定：core / max 可以在运行期调整。
     * adaptive core 覆盖造成的临时缩放不触发 restartRequired，但会通过
     * adaptiveOverride 字段单独暴露。</p>
     */
    public Map<String, Object> getHardVersusEffectiveGap() {
        AgentLlmProperties.ExecutorConfig executorConfig = configLoader.current()
                .map(AgentLlmProperties::getExecutor)
                .orElse(null);
        AgentLlmProperties.ExecutorConfig currentConfig = null;
        if (executorConfig != null && executorConfig.getParallel() != null) {
            currentConfig = executorConfig.getParallel().getCurrent();
        }
        if (currentConfig == null) {
            currentConfig = executorConfig;
        }

        int requestedCore = valueOrDefault(currentConfig == null ? null : currentConfig.getCorePoolSize(),
                hardLimits.getCorePoolSize());
        int requestedMax = valueOrDefault(currentConfig == null ? null : currentConfig.getMaxPoolSize(),
                hardLimits.getMaxPoolSize());
        int requestedQueue = valueOrDefault(currentConfig == null ? null : currentConfig.getQueueCapacity(),
                hardLimits.getQueueCapacity());
        String requestedPrefix = firstNonBlank(
                currentConfig == null ? null : currentConfig.getThreadNamePrefix(),
                hardLimits.getThreadNamePrefix());

        LangchainRunExecutorLimits normalized = normalizeCurrent(currentConfig);
        LangchainRunExecutorLimits effective = applyOverrideIfSet(normalized);

        Integer adaptiveOverride = this.adaptiveCoreOverride;
        boolean adaptiveAdjusted = adaptiveOverride != null
                && effective.getCorePoolSize() != normalized.getCorePoolSize();

        Map<String, Object> coreDim = dimension(hardLimits.getCorePoolSize(), requestedCore,
                normalized.getCorePoolSize(), effective.getCorePoolSize());

        Map<String, Object> maxDim = dimension(hardLimits.getMaxPoolSize(), requestedMax,
                normalized.getMaxPoolSize(), effective.getMaxPoolSize());

        Map<String, Object> queueDim = dimension(hardLimits.getQueueCapacity(), requestedQueue,
                normalized.getQueueCapacity(), effective.getQueueCapacity());

        boolean prefixChanged = !requestedPrefix.equals(hardLimits.getThreadNamePrefix());
        Map<String, Object> prefixDim = new LinkedHashMap<>();
        prefixDim.put("hard", hardLimits.getThreadNamePrefix());
        prefixDim.put("requested", requestedPrefix);
        prefixDim.put("effective", effective.getThreadNamePrefix());
        prefixDim.put("clamped", prefixChanged);

        boolean restartRequired = prefixChanged;

        Map<String, Object> dimensions = new LinkedHashMap<>();
        dimensions.put("corePoolSize", coreDim);
        dimensions.put("maxPoolSize", maxDim);
        dimensions.put("queueCapacity", queueDim);
        dimensions.put("threadNamePrefix", prefixDim);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("restartRequired", restartRequired);
        result.put("dimensions", dimensions);
        if (adaptiveOverride != null) {
            result.put("adaptiveOverride", adaptiveOverride);
        }
        if (adaptiveAdjusted) {
            result.put("adaptiveAdjusted", true);
        }
        return result;
    }

    private Map<String, Object> dimension(int hard, int requested, int staticNormalized, int finalEffective) {
        Map<String, Object> dim = new LinkedHashMap<>();
        dim.put("hard", hard);
        dim.put("requested", requested);
        dim.put("effective", finalEffective);
        dim.put("clamped", requested != staticNormalized);
        return dim;
    }

    /** 设置运行期 core 覆盖；传 null 清除覆盖并回到当前配置值。 */
    public void setAdaptiveCoreOverride(Integer core) {
        this.adaptiveCoreOverride = core;
        applyPhysicalPool();
    }

    public Integer getAdaptiveCoreOverride() {
        return adaptiveCoreOverride;
    }

    @EventListener(ContextRefreshedEvent.class)
    public void applyPhysicalPoolWhenContextReady() {
        applyPhysicalPool();
    }

    @EventListener
    public void onAgentLlmSnapshotApplied(AgentLlmSnapshotAppliedEvent event) {
        applyPhysicalPool();
    }

    void applyPhysicalPool() {
        if (physicalPool == null) {
            return;
        }
        ThreadPoolTaskExecutor executor = physicalPool.getIfAvailable();
        if (executor == null) {
            return;
        }
        LangchainRunExecutorLimits wanted = currentLimits();
        synchronized (physicalPoolLock) {
            applyPoolSizes(executor, wanted.getCorePoolSize(), wanted.getMaxPoolSize());
        }
    }

    /**
     * 扩容先提高上限再提高核心数；缩容先降核心数再降上限。queueCapacity 保持 0，这里不改队列。
     */
    static void applyPoolSizes(ThreadPoolTaskExecutor executor, int targetCore, int targetMax) {
        int max = Math.max(1, targetMax);
        int core = Math.max(1, Math.min(targetCore, max));
        int currentCore = executor.getCorePoolSize();
        int currentMax = executor.getMaxPoolSize();
        if (max > currentMax) {
            executor.setMaxPoolSize(max);
            executor.setCorePoolSize(core);
            return;
        }
        executor.setCorePoolSize(Math.min(core, currentMax));
        executor.setMaxPoolSize(max);
        if (executor.getCorePoolSize() != core) {
            executor.setCorePoolSize(core);
        }
    }

    private LangchainRunExecutorLimits resolveHardLimits(AgentLlmProperties.ExecutorConfig executorConfig,
                                                         int defaultCorePoolSize,
                                                         int defaultMaxPoolSize,
                                                         int defaultQueueCapacity,
                                                         String defaultThreadNamePrefix) {
        AgentLlmProperties.ExecutorConfig hardConfig = null;
        if (executorConfig != null && executorConfig.getParallel() != null) {
            hardConfig = executorConfig.getParallel().getHard();
        }
        if (hardConfig == null) {
            hardConfig = executorConfig;
        }
        int core = valueOrDefault(hardConfig == null ? null : hardConfig.getCorePoolSize(), defaultCorePoolSize);
        int max = valueOrDefault(hardConfig == null ? null : hardConfig.getMaxPoolSize(), defaultMaxPoolSize);
        int queue = valueOrDefault(hardConfig == null ? null : hardConfig.getQueueCapacity(), defaultQueueCapacity);
        String prefix = firstNonBlank(
                hardConfig == null ? null : hardConfig.getThreadNamePrefix(),
                executorConfig == null ? null : executorConfig.getThreadNamePrefix(),
                defaultThreadNamePrefix);
        return new LangchainRunExecutorLimits(core, max, queue, prefix);
    }

    private LangchainRunExecutorLimits normalizeCurrent(AgentLlmProperties.ExecutorConfig currentConfig) {
        int requestedCore = valueOrDefault(currentConfig == null ? null : currentConfig.getCorePoolSize(),
                hardLimits.getCorePoolSize());
        int requestedMax = valueOrDefault(currentConfig == null ? null : currentConfig.getMaxPoolSize(),
                hardLimits.getMaxPoolSize());
        int requestedQueue = valueOrDefault(currentConfig == null ? null : currentConfig.getQueueCapacity(),
                hardLimits.getQueueCapacity());
        String prefix = hardLimits.getThreadNamePrefix();
        int max = Math.max(1, requestedMax);
        int core = Math.max(1, Math.min(requestedCore, max));
        int queue = Math.max(0, requestedQueue);
        return new LangchainRunExecutorLimits(core, max, queue, prefix);
    }

    private int valueOrDefault(Integer value, int fallback) {
        return value == null ? fallback : value;
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
