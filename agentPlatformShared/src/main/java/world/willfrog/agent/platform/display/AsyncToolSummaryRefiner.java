package world.willfrog.agent.platform.display;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 工具摘要的异步润色扩展接口。
 *
 * <p>V1.6 默认关闭，由 {@link NoopAsyncToolSummaryRefiner} 注册空实现；开启后也不在主执行线程里
 * 等待模型返回。返回的摘要经统一脱敏与长度限制后才允许写回和推送。</p>
 */
public interface AsyncToolSummaryRefiner {

    CompletableFuture<Optional<ToolDisplaySummaryResult>> refineAsync(
            ToolDisplaySummaryContext context, ToolDisplaySummaryResult ruleResult);
}
