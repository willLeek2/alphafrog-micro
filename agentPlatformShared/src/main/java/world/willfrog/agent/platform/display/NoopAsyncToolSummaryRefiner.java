package world.willfrog.agent.platform.display;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.springframework.stereotype.Component;

/** 默认空实现：V1.6 不调用任何额外模型。 */
@Component
public class NoopAsyncToolSummaryRefiner implements AsyncToolSummaryRefiner {

    @Override
    public CompletableFuture<Optional<ToolDisplaySummaryResult>> refineAsync(
            ToolDisplaySummaryContext context, ToolDisplaySummaryResult ruleResult) {
        return CompletableFuture.completedFuture(Optional.empty());
    }
}
