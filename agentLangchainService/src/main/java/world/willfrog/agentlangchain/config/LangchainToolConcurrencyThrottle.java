package world.willfrog.agentlangchain.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agentlangchain.execution.ToolThrottleResult;

import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.registry.AgentToolRegistry.ToolDeclaration;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 用公平 {@link Semaphore} 限制登记表里 {@code concurrencyThrottled=true} 的工具前台并发。
 *
 * <p>当前只有 executePython 登记为需要闸门，其他工具直接通过。permit 的作用范围是工具
 * 调用入口，数据库里的持久容量预留由其他机制负责，同步工具也不会因此自动获得
 * 后台恢复能力。等待时间、超时数和执行耗时按工具累计，供观测与后续自适应使用。</p>
 *
 * <p><b>作用域</b>：本类使用 <em>JVM 进程内</em> Semaphore；多实例部署时每个实例
 * 各自计数、各自封顶，容量保证只覆盖单个进程。运维估算全局限流时使用公式：
 * {@code 全局许可近似 ≈ 实例数 × 每实例 maxPermits}（本类默认/配置的每实例 permits）。
 * 观测快照字段 {@code scope} 固定为 {@code "per-node"}，低基数、无用户/run 标识。</p>
 */
@Component
@Slf4j
public class LangchainToolConcurrencyThrottle {

    private final boolean enabled;
    private final Semaphore semaphore;
    private final long timeoutSeconds;
    private final int maxPermits;

    // 每个工具的低基数累计指标；这里只保存计数/总量，不保存用户或 runId。
    private final Map<String, AtomicLong> timeoutCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> waitMsTotal = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> waitCount = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> execMsTotal = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> execCount = new ConcurrentHashMap<>();

    public LangchainToolConcurrencyThrottle(
            @Value("${agent.langchain.tool.throttle.enabled:false}") boolean enabled,
            @Value("${agent.langchain.tool.throttle.sandbox-max-concurrent:20}") int maxConcurrent,
            @Value("${agent.langchain.tool.throttle.timeout-seconds:60}") long timeoutSeconds) {
        this.enabled = enabled;
        this.timeoutSeconds = timeoutSeconds;
        this.maxPermits = Math.max(1, maxConcurrent);
        this.semaphore = new Semaphore(this.maxPermits, true); // 公平模式按等待顺序发 permit。
    }

    /**
     * 尝试为工具拿到 permit。
     *
     * @return 只有真正取得 permit 时 acquired 才为 true；调用 release 前必须检查该标志。
     */
    public ToolThrottleResult tryAcquire(String toolName) {
        if (!enabled || !isConcurrencyThrottled(toolName)) {
            return ToolThrottleResult.notThrottled(toolName);
        }

        long waitStartedAt = System.currentTimeMillis();
        boolean acquired = false;
        try {
            acquired = semaphore.tryAcquire(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 恢复中断位，让上层取消逻辑仍能观察到。
            long waitedMs = System.currentTimeMillis() - waitStartedAt;
            timeoutCounts.computeIfAbsent(toolName, k -> new AtomicLong()).incrementAndGet();
            log.warn("Tool throttle interrupted: tool={} waitMs={} availablePermits={}",
                    toolName, waitedMs, semaphore.availablePermits());
            return ToolThrottleResult.interrupted(toolName, waitedMs);
        }

        long waitedMs = System.currentTimeMillis() - waitStartedAt;
        waitMsTotal.computeIfAbsent(toolName, k -> new AtomicLong()).addAndGet(waitedMs);
        waitCount.computeIfAbsent(toolName, k -> new AtomicLong()).incrementAndGet();

        if (!acquired) {
            timeoutCounts.computeIfAbsent(toolName, k -> new AtomicLong()).incrementAndGet();
            log.warn("Tool throttle timeout: tool={} waitMs={} availablePermits={} queueLength={}",
                    toolName, waitedMs, semaphore.availablePermits(), semaphore.getQueueLength());
            return ToolThrottleResult.timeout(toolName, waitedMs, semaphore.availablePermits());
        }

        return ToolThrottleResult.acquired(toolName);
    }

    /**
     * 释放 permit；ToolThrottleResult 内部做一次性标记，重复 finally 不会多释放。
     */
    public void release(ToolThrottleResult result) {
        if (result == null || !result.acquired()) return;
        if (result.markReleased()) {
            semaphore.release();
        }
    }

    /**
     * 记录所有工具的执行耗时作为基线；等待与超时指标按被限流的工具分别累计，
     * 与全量耗时基线不同是设计使然。
     */
    public void recordExecution(String toolName, long durationMs) {
        if (durationMs <= 0) return;
        execCount.computeIfAbsent(toolName, k -> new AtomicLong()).incrementAndGet();
        execMsTotal.computeIfAbsent(toolName, k -> new AtomicLong()).addAndGet(durationMs);
    }

    // ── 观测快照：返回副本/标量，调用方不能修改 semaphore 状态 ──

    /**
     * 返回本实例工具前台限流观测快照。
     *
     * <p>稳定字段 {@code scope} 恒为 {@code "per-node"}，标明计数仅覆盖本 JVM；
     * 多实例时请按「实例数 × 每实例 maxPermits」估算全局许可，勿当作集群配额。</p>
     */
    public Map<String, Object> throttleMetrics() {
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("scope", "per-node");
        metrics.put("enabled", enabled);
        metrics.put("maxPermits", maxPermits);
        metrics.put("availablePermits", semaphore.availablePermits());
        metrics.put("queueLength", semaphore.getQueueLength());
        metrics.put("timeoutSeconds", timeoutSeconds);
        metrics.put("timeoutCounts", toLongMap(timeoutCounts));
        metrics.put("waitMsTotal", toLongMap(waitMsTotal));
        metrics.put("waitCount", toLongMap(waitCount));
        metrics.put("execMsTotal", toLongMap(execMsTotal));
        metrics.put("execCount", toLongMap(execCount));
        return metrics;
    }

    /**
     * 按工具登记表判断是否纳入前台并发闸门。未登记返回 false。
     */
    public static boolean isConcurrencyThrottled(String toolName) {
        return AgentToolRegistry.find(toolName)
                .map(ToolDeclaration::concurrencyThrottled)
                .orElse(false);
    }

    /** 直接读一条声明上的并发闸门成员标记。 */
    public static boolean isConcurrencyThrottled(ToolDeclaration declaration) {
        return declaration != null && declaration.concurrencyThrottled();
    }

    private static Map<String, Long> toLongMap(Map<String, AtomicLong> source) {
        Map<String, Long> result = new ConcurrentHashMap<>();
        source.forEach((k, v) -> result.put(k, v.get()));
        return result;
    }

}
