package world.willfrog.agent.platform.display;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;

/**
 * 工具摘要异步润色的协调器。
 *
 * <p>V1.6 默认由配置开关 {@code agent.observability.tool-summary.llm-refiner.enabled=false}
 * 关闭，关闭时直接返回，不提交任何后台任务，也不触发任何额外模型调用。开启后，在独立守护线程池
 * 中等待 {@link AsyncToolSummaryRefiner} 返回润色结果，再更新工具轨迹并用
 * {@code seq=0, durable=false} 的 {@code TOOL_CALL_SUMMARY_UPDATED} 实时事件刷新页面卡片。</p>
 */
@Component
public class ToolSummaryRefinerCoordinator {

    public static final String EVENT_TYPE = "TOOL_CALL_SUMMARY_UPDATED";
    private static final Logger log = LoggerFactory.getLogger(ToolSummaryRefinerCoordinator.class);
    private static final long REFINE_TIMEOUT_SECONDS = 8L;

    private final AsyncToolSummaryRefiner refiner;
    private final AgentRunObservabilityService observabilityService;
    private final AgentRunEventService eventService;
    private final boolean enabled;
    private final ExecutorService executor;

    @Autowired
    public ToolSummaryRefinerCoordinator(AsyncToolSummaryRefiner refiner,
                                         AgentRunObservabilityService observabilityService,
                                         AgentRunEventService eventService,
                                         @Value("${agent.observability.tool-summary.llm-refiner.enabled:false}")
                                         boolean enabled) {
        this(refiner, observabilityService, eventService, enabled, defaultExecutor());
    }

    /** 可注入执行器的构造器：单元测试用单线程执行器等待任务真正结束。 */
    ToolSummaryRefinerCoordinator(AsyncToolSummaryRefiner refiner,
                                  AgentRunObservabilityService observabilityService,
                                  AgentRunEventService eventService,
                                  boolean enabled,
                                  ExecutorService executor) {
        this.refiner = refiner;
        this.observabilityService = observabilityService;
        this.eventService = eventService;
        this.enabled = enabled;
        this.executor = executor;
    }

    private static ExecutorService defaultExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        return Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "tool-summary-refiner-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 提交一次异步摘要润色。调用方只在工具执行结束后调用，不等待返回值。
     */
    public void refineAsync(String runId,
                            String toolCallId,
                            ToolDisplaySummaryContext context,
                            ToolDisplaySummaryResult ruleResult) {
        if (!enabled || refiner == null || runId == null || runId.isBlank()
                || toolCallId == null || toolCallId.isBlank()
                || context == null || ruleResult == null) {
            return;
        }
        try {
            executor.submit(() -> runRefine(runId, toolCallId, context, ruleResult));
        } catch (Exception e) {
            log.warn("[ToolSummaryRefiner] submit failed: runId={}, toolCallId={}, error={}",
                    runId, toolCallId, e.getMessage());
        }
    }

    private void runRefine(String runId,
                           String toolCallId,
                           ToolDisplaySummaryContext context,
                           ToolDisplaySummaryResult ruleResult) {
        try {
            CompletableFuture<Optional<ToolDisplaySummaryResult>> future =
                    refiner.refineAsync(context, ruleResult);
            if (future == null) {
                return;
            }
            Optional<ToolDisplaySummaryResult> refined;
            try {
                refined = future.get(REFINE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException timeout) {
                future.cancel(true);
                log.warn("[ToolSummaryRefiner] refine timed out: runId={}, toolCallId={}", runId, toolCallId);
                return;
            }
            if (refined == null || refined.isEmpty() || refined.get() == null) {
                return;
            }
            ToolDisplaySummaryResult candidate = refined.get();
            String summary = RuleBasedToolDisplaySummaryGenerator.finishText(
                    candidate.displaySummary() != null && !candidate.displaySummary().isBlank()
                            ? candidate.displaySummary()
                            : ruleResult.displaySummary());
            if (summary == null || summary.isBlank()) {
                return;
            }
            boolean updated = observabilityService.updateToolDisplaySummary(runId, toolCallId, summary);
            if (!updated) {
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tool_call_id", toolCallId);
            payload.put("display_summary", summary);
            payload.put("summary_version", 2);
            eventService.publishLiveOnly(runId, EVENT_TYPE, payload);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("[ToolSummaryRefiner] refine failed (ignored): runId={}, toolCallId={}, error={}",
                    runId, toolCallId, e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
