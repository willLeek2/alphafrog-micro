package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.registry.AgentToolRegistry.BatchCountKeys;
import world.willfrog.agent.tools.registry.AgentToolRegistry.ToolDeclaration;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 按工具权重在单节点内发放并行许可。
 *
 * <p><b>作用域（D25 / Risks 3.1.4）</b>：内部使用的是 <em>JVM 进程内</em>
 * {@link Semaphore}；多实例部署时各节点各自按本节点 {@code maxWeight} 计数，
 * <em>不是</em>分布式容量保证，也不得宣传为「全集群封顶」。运维估算时使用公式：
 * {@code 全局权重许可近似 ≈ 实例数 × 每节点 maxWeight}。
 * 登记表里 {@code weightLimitExempt=true} 的工具（当前是 {@code checkParallelLimits} /
 * {@code searchWeb}）不占权重；本类不新增
 * 公共观测 endpoint。许可排队窗口见 {@link #DEFAULT_ACQUIRE_WAIT_SECONDS}。</p>
 *
 * <p>排队发生在调用方已经持有上游工具并发闸门（Langchain4j 侧的并发信号量）期间。
 * 上游闸门 {@code LangchainToolConcurrencyThrottle} 开关默认关闭
 * （{@code agent.langchain.tool.throttle.enabled} 默认 {@code false}），关闭时不排队、立即放行。
 * 开关打开时该闸门默认最多等待 60 秒（{@code timeout-seconds} 默认 60）。
 * 本方法再叠加权重许可排队窗口 {@link #DEFAULT_ACQUIRE_WAIT_SECONDS} 秒
 * （配置 {@code acquireWaitSeconds} 为正数时用配置值覆盖）。
 * 因此闸门开关打开时，单次工具调用最坏等待是上游闸门 60 秒加上本窗口 3 秒。</p>
 */
@Service
@RequiredArgsConstructor
public class ToolWeightedLimitService {

    private static final int DEFAULT_MAX_WEIGHT = 12;
    private static final int DEFAULT_TOOL_WEIGHT = 2;
    /** 权重许可排队窗口缺省秒数；配置未给出正数时使用。 */
    public static final int DEFAULT_ACQUIRE_WAIT_SECONDS = 3;

    private final AgentLlmProperties llmProperties;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private AgentLlmLocalConfigLoader localConfigLoader;

    private volatile Semaphore semaphore;
    private volatile int configuredMaxWeight = -1;

    public Optional<WeightLease> tryAcquire(String toolName, Map<String, Object> params) {
        AgentLlmProperties.ToolWeightedLimit config = resolveConfig();
        if (!Boolean.TRUE.equals(config.getEnabled())) {
            return Optional.of(WeightLease.noop());
        }
        if (isWeightLimitExempt(toolName)) {
            return Optional.of(WeightLease.noop());
        }

        AgentLlmProperties.ToolWeightEntry entry = config.getTools().get(nvl(toolName));
        if (entry == null) {
            return Optional.of(WeightLease.noop());
        }
        if (entry.isRequiresAdjFactorEnabled() && !isAdjFactorEnabled()) {
            return Optional.of(WeightLease.noop());
        }

        int unitWeight = positiveOrDefault(entry.getWeight(), positiveOrDefault(config.getDefaultWeight(), DEFAULT_TOOL_WEIGHT));
        int maxBatchItems = positiveOrDefault(entry.getMaxBatchItems(), 1);
        int batchItems = Math.max(1, countBatchItems(toolName, params));
        int effectiveWeight = unitWeight * Math.min(batchItems, maxBatchItems);
        if (effectiveWeight <= 0) {
            return Optional.of(WeightLease.noop());
        }

        Semaphore activeSemaphore = resolveSemaphore(config);
        int waitSeconds = resolveAcquireWaitSeconds(config);
        long startedNanos = System.nanoTime();
        boolean acquired;
        try {
            acquired = activeSemaphore.tryAcquire(effectiveWeight, waitSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        long waitMillis = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
        if (!acquired) {
            return Optional.empty();
        }
        return Optional.of(new WeightLease(effectiveWeight, activeSemaphore, waitMillis));
    }

    /**
     * 当前配置解析出的排队等待秒数。配置为空、0、负数时返回
     * {@link #DEFAULT_ACQUIRE_WAIT_SECONDS}。
     */
    public int currentAcquireWaitSeconds() {
        return resolveAcquireWaitSeconds(resolveConfig());
    }

    private int resolveAcquireWaitSeconds(AgentLlmProperties.ToolWeightedLimit config) {
        Integer configured = config.getAcquireWaitSeconds();
        if (configured != null && configured > 0) {
            return configured;
        }
        return DEFAULT_ACQUIRE_WAIT_SECONDS;
    }

    public int previewEffectiveWeight(String toolName, Map<String, Object> params) {
        AgentLlmProperties.ToolWeightedLimit config = resolveConfig();
        if (!Boolean.TRUE.equals(config.getEnabled())) {
            return 0;
        }
        AgentLlmProperties.ToolWeightEntry entry = config.getTools().get(nvl(toolName));
        if (entry == null) {
            return 0;
        }
        int unitWeight = positiveOrDefault(entry.getWeight(), positiveOrDefault(config.getDefaultWeight(), DEFAULT_TOOL_WEIGHT));
        int maxBatchItems = positiveOrDefault(entry.getMaxBatchItems(), 1);
        int batchItems = Math.max(1, countBatchItems(toolName, params));
        return unitWeight * Math.min(batchItems, maxBatchItems);
    }

    private AgentLlmProperties.ToolWeightedLimit resolveConfig() {
        if (localConfigLoader != null) {
            AgentLlmProperties.ToolWeightedLimit local = localConfigLoader.current()
                    .map(AgentLlmProperties::getRuntime)
                    .map(AgentLlmProperties.Runtime::getParallel)
                    .map(AgentLlmProperties.Parallel::getToolWeightedLimit)
                    .orElse(null);
            if (local != null) {
                return local;
            }
        }
        if (llmProperties.getRuntime() != null
                && llmProperties.getRuntime().getParallel() != null
                && llmProperties.getRuntime().getParallel().getToolWeightedLimit() != null) {
            return llmProperties.getRuntime().getParallel().getToolWeightedLimit();
        }
        return new AgentLlmProperties.ToolWeightedLimit();
    }

    private Semaphore resolveSemaphore(AgentLlmProperties.ToolWeightedLimit config) {
        int maxWeight = positiveOrDefault(config.getMaxWeight(), DEFAULT_MAX_WEIGHT);
        if (semaphore == null || configuredMaxWeight != maxWeight) {
            synchronized (this) {
                if (semaphore == null || configuredMaxWeight != maxWeight) {
                    semaphore = new Semaphore(maxWeight, true);
                    configuredMaxWeight = maxWeight;
                }
            }
        }
        return semaphore;
    }

    private boolean isAdjFactorEnabled() {
        if (localConfigLoader != null) {
            Boolean local = localConfigLoader.current()
                    .map(AgentLlmProperties::getRuntime)
                    .map(AgentLlmProperties.Runtime::getExecution)
                    .map(AgentLlmProperties.Execution::getAdjFactorEnabled)
                    .orElse(null);
            if (local != null) {
                return local;
            }
        }
        if (llmProperties.getRuntime() != null && llmProperties.getRuntime().getExecution() != null) {
            Boolean enabled = llmProperties.getRuntime().getExecution().getAdjFactorEnabled();
            if (enabled != null) {
                return enabled;
            }
        }
        return false;
    }

    /**
     * 按工具名查登记表的批量计数键族，再按族别计数。未登记按 1 计。
     */
    private int countBatchItems(String toolName, Map<String, Object> params) {
        BatchCountKeys keys = AgentToolRegistry.find(toolName)
                .map(ToolDeclaration::batchCountKeys)
                .orElse(BatchCountKeys.NONE);
        return countBatchItems(keys, params);
    }

    /**
     * 按登记的批量计数键族计数。QUERY / TS_CODE / DATES 各自沿用原来的参数键列表。
     */
    public static int countBatchItems(BatchCountKeys keys, Map<String, Object> params, ObjectMapper objectMapper) {
        Map<String, Object> source = params == null ? Map.of() : params;
        BatchCountKeys family = keys == null ? BatchCountKeys.NONE : keys;
        return switch (family) {
            case QUERY -> countBatchValues(
                    firstNonBlank(source, "query", "keyword", "arg0"), objectMapper);
            case TS_CODE -> countBatchValues(
                    firstNonBlank(source, "tsCode", "ts_code", "code", "stock_code", "index_code", "arg0"),
                    objectMapper);
            case DATES -> countBatchValues(
                    firstNonBlank(source, "date", "dates", "tradeDate", "tradeDates", "trade_date", "trade_dates", "arg0"),
                    objectMapper);
            case NONE -> 1;
        };
    }

    private int countBatchItems(BatchCountKeys keys, Map<String, Object> params) {
        return countBatchItems(keys, params, objectMapper);
    }

    /** 直接读一条声明上的权重豁免标记。 */
    public static boolean isWeightLimitExempt(ToolDeclaration declaration) {
        return declaration != null && declaration.weightLimitExempt();
    }

    /** 按工具名查登记表；未登记返回 false。 */
    public static boolean isWeightLimitExempt(String toolName) {
        return AgentToolRegistry.find(toolName)
                .map(ToolDeclaration::weightLimitExempt)
                .orElse(false);
    }

    private static int countBatchValues(String raw, ObjectMapper objectMapper) {
        if (raw == null || raw.isBlank()) {
            return 1;
        }
        List<String> values = parseBatchValues(raw.trim(), objectMapper);
        return Math.max(1, values.size());
    }

    private static List<String> parseBatchValues(String text, ObjectMapper objectMapper) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        if (text.startsWith("[") && text.endsWith("]")) {
            try {
                List<?> arr = objectMapper.readValue(text, List.class);
                for (Object item : arr) {
                    String value = item == null ? "" : String.valueOf(item).trim();
                    if (!value.isBlank()) {
                        values.add(value);
                    }
                }
            } catch (Exception ignore) {
                // JSON 数组解析失败时改用竖线切分
            }
        }
        if (values.isEmpty()) {
            for (String part : text.split("\\|")) {
                String value = part == null ? "" : part.trim();
                if (!value.isBlank()) {
                    values.add(value);
                }
            }
        }
        if (values.isEmpty()) {
            values.add(text);
        }
        return new ArrayList<>(values);
    }

    private static String firstNonBlank(Map<String, Object> source, String... keys) {
        for (String key : keys) {
            Object value = source.get(key);
            if (value == null) {
                continue;
            }
            String text = String.valueOf(value).trim();
            if (!text.isEmpty()) {
                return text;
            }
        }
        return "";
    }

    private int positiveOrDefault(Integer value, int defaultValue) {
        return value != null && value > 0 ? value : defaultValue;
    }

    private String nvl(String text) {
        return text == null ? "" : text;
    }

    public static final class WeightLease {
        private static final WeightLease NOOP = new WeightLease(0, null, 0L);

        private final int weight;
        private final Semaphore semaphore;
        private final long waitMillis;

        private WeightLease(int weight, Semaphore semaphore, long waitMillis) {
            this.weight = weight;
            this.semaphore = semaphore;
            this.waitMillis = Math.max(0L, waitMillis);
        }

        static WeightLease noop() {
            return NOOP;
        }

        /**
         * 本次为取得许可而排队等待的毫秒数。noop 租约为 0；立即取得时也是 0 或接近 0。
         */
        public long waitMillis() {
            return waitMillis;
        }

        public void release() {
            if (weight > 0 && semaphore != null) {
                semaphore.release(weight);
            }
        }
    }
}
