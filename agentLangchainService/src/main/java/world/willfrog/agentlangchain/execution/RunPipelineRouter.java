package world.willfrog.agentlangchain.execution;

import org.springframework.context.annotation.Primary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agentlangchain.control.LangchainRunConcurrencyScheduler;
import world.willfrog.agentlangchain.tooljob.ToolJobResumeContext;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Run 调度入口。
 *
 * <p>第七步删除了第一版调度路径，新建、重启、追问与恢复都只进入双池入口。
 * 历史 `LEGACY` 与 `DUAL_POOL_V1` 运行不再支持继续执行；控制入口对它们的请求
 * 返回明确的「历史版本运行不再支持该操作」提示，本类不再为它们保留分支。</p>
 */
@Primary
@Component
public class RunPipelineRouter implements LangchainLinearRunPipeline {

    private final DualPoolRunPipeline dualPoolPipeline;

    @Autowired
    public RunPipelineRouter(DualPoolRunPipeline dualPoolPipeline) {
        this.dualPoolPipeline = dualPoolPipeline;
    }

    @Override
    public void launchAsync(AgentRun run) {
        dualPoolPipeline.launchAsync(run);
    }

    @Override
    public void launchAsync(AgentRun run, LangchainRunConcurrencyScheduler.Reservation reservation) {
        dualPoolPipeline.launchAsync(run, reservation);
    }

    @Override
    public boolean launchRestartedAsync(AgentRun run) {
        if (run == null || run.getId() == null || run.getId().isBlank()) {
            return false;
        }
        return dualPoolPipeline.launchRestartedAsync(run);
    }

    @Override
    public boolean launchResumedAsync(AgentRun run,
                                      ToolJobResumeContext context,
                                      BooleanSupplier terminalConsumed,
                                      Consumer<Boolean> completion) {
        return dualPoolPipeline.launchResumedAsync(run, context, terminalConsumed, completion);
    }
}
