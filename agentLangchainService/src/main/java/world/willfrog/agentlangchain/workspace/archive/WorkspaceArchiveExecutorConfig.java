package world.willfrog.agentlangchain.workspace.archive;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 归档上传线程池。事件线程只写入冻结快照，打包上传在这个池上执行，避免阻塞终态发布。
 */
@Configuration
@ConditionalOnExpression("${agent.langchain.provider.enabled:false} and ${agent.workspace.archive-enabled:false}")
public class WorkspaceArchiveExecutorConfig {

    @Bean(name = "workspaceArchiveExecutor")
    public ThreadPoolTaskExecutor workspaceArchiveExecutor(
            @Value("${agent.workspace.archive.executor.core-pool-size:2}") int corePoolSize,
            @Value("${agent.workspace.archive.executor.max-pool-size:4}") int maxPoolSize,
            @Value("${agent.workspace.archive.executor.queue-capacity:200}") int queueCapacity) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("workspace-archive-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
