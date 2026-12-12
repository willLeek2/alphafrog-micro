package world.willfrog.agentlangchain.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import world.willfrog.agent.platform.capacity.SchedulerBackpressureProbe;
import world.willfrog.agent.platform.capacity.SchedulerCapacityMetrics;
import world.willfrog.agent.platform.capacity.SchedulerPermitLedger;
import world.willfrog.agent.platform.capacity.SchedulerStateStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agentlangchain.control.dualpool.DualPoolDispatcher;
import world.willfrog.agentlangchain.control.dualpool.DualPoolSchedulerSettings;
import world.willfrog.agentlangchain.control.dualpool.FrozenEffectiveSettings;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * Run worker 的物理线程池配置。
 *
 * <p>物理线程池只执行已经被业务调度器批准的任务，因此 queueCapacity 固定为 0；
 * FIFO、动态 queue 容量、core/max 准入和公平提升全部由
 * {@code LangchainRunConcurrencyScheduler} 维护，避免出现“业务队列看不到的第二层积压”。</p>
 */
@Configuration
public class LangchainRunAsyncConfig {

    @Bean(name = "agentLangchainRunTaskExecutor")
    public ThreadPoolTaskExecutor agentLangchainRunTaskExecutor(
            @Value("${agent.langchain.run.executor.keep-alive-seconds:60}") int keepAliveSeconds,
            LangchainRunExecutorLimitsResolver limitsResolver) {
        LangchainRunExecutorLimits hard = limitsResolver.hardLimits();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(hard.getCorePoolSize());
        executor.setMaxPoolSize(hard.getMaxPoolSize());
        // 业务调度器维护唯一队列，物理线程池的 queueCapacity 固定为 0。
        // core / max 由 LangchainRunExecutorLimitsResolver 在运行期按
        // 扩容先 max 再 core、缩容先 core 再 max 调整，这里不改队列。
        executor.setQueueCapacity(0);
        executor.setKeepAliveSeconds(keepAliveSeconds);
        executor.setThreadNamePrefix(hard.getThreadNamePrefix());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // AgentServiceShutdownState 在自然处理窗口内保持执行器可用，窗口结束后主动
        // 中断剩余任务并写失败终态。Bean 销毁阶段不得重新等待一遍完整处理期限。
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(0);
        return executor;
    }

    /**
     * 双池版本的 Run 协调线程池。这里的任务只允许执行一次短协调回合：读取数据库、
     * 推进编排状态、创建节点工作项，然后立即退出，不能在该线程内等待节点完成。
     */
    @Bean(name = "agentLangchainRunCoordinationTaskExecutor")
    public ThreadPoolTaskExecutor agentLangchainRunCoordinationTaskExecutor(
            FrozenEffectiveSettings frozenEffectiveSettings,
            @Value("${agent.langchain.dual-pool.run-worker.core-pool-size:2}") int corePoolSize,
            @Value("${agent.langchain.dual-pool.run-worker.max-pool-size:2}") int maxPoolSize,
            @Value("${agent.langchain.dual-pool.run-worker.keep-alive-seconds:60}") int keepAliveSeconds,
            @Value("${agent.langchain.dual-pool.run-worker.thread-name-prefix:agent-run-coordination-}")
            String threadNamePrefix) {
        ThreadPoolTaskExecutor executor =
                directHandoffExecutor(corePoolSize, maxPoolSize, keepAliveSeconds, threadNamePrefix);
        registerPoolValues(frozenEffectiveSettings, "agentLangchainRunCoordinationTaskExecutor", executor,
                DualPoolSchedulerSettings.KEY_RUN_WORKER_CORE_POOL_SIZE,
                DualPoolSchedulerSettings.KEY_RUN_WORKER_MAX_POOL_SIZE,
                DualPoolSchedulerSettings.KEY_RUN_WORKER_KEEP_ALIVE_SECONDS,
                DualPoolSchedulerSettings.KEY_RUN_WORKER_THREAD_NAME_PREFIX);
        return executor;
    }

    /**
     * 双池版本的节点执行线程池。它只消费已经在数据库中成功领取的节点工作项，
     * 与 Run 协调线程完全分开，避免慢节点占住协调名额。
     *
     * <p>Bean 名保持与注入点（`DualPoolDispatcher` 的限定名）一致的那个拼法：显式指定 Bean 名之后
     * 方法名不再作为别名保留，两个名字差一个字母，服务启动时就会找不到这个线程池。健康读数里
     * 登记用的名字与本名一致，不再另起一个拼法。</p>
     */
    @Bean(name = "agentLangchainNodeTaskExecutor")
    public ThreadPoolTaskExecutor agentLangchainNodeTaskExecutor(
            FrozenEffectiveSettings frozenEffectiveSettings,
            @Value("${agent.langchain.dual-pool.node-worker.core-pool-size:4}") int corePoolSize,
            @Value("${agent.langchain.dual-pool.node-worker.max-pool-size:4}") int maxPoolSize,
            @Value("${agent.langchain.dual-pool.node-worker.keep-alive-seconds:60}") int keepAliveSeconds,
            @Value("${agent.langchain.dual-pool.node-worker.thread-name-prefix:agent-node-}")
            String threadNamePrefix) {
        ThreadPoolTaskExecutor executor =
                directHandoffExecutor(corePoolSize, maxPoolSize, keepAliveSeconds, threadNamePrefix);
        registerPoolValues(frozenEffectiveSettings, "agentLangchainNodeTaskExecutor", executor,
                DualPoolSchedulerSettings.KEY_NODE_WORKER_CORE_POOL_SIZE,
                DualPoolSchedulerSettings.KEY_NODE_WORKER_MAX_POOL_SIZE,
                DualPoolSchedulerSettings.KEY_NODE_WORKER_KEEP_ALIVE_SECONDS,
                DualPoolSchedulerSettings.KEY_NODE_WORKER_THREAD_NAME_PREFIX);
        return executor;
    }

    /**
     * 取消提交后唤醒停机工人。批次会同步等待沙箱远程调用，必须与协调池、节点池分开；
     * 也不能用零队列，否则池忙时 {@code AbortPolicy} 会拒绝这次唤醒。
     */
    @Bean(name = "cancelPostCommitExecutor")
    public ThreadPoolTaskExecutor cancelPostCommitExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("agent-cancel-stop-worker-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(0);
        return executor;
    }

    /**
     * 把线程池构造完之后真正在用的值登记到读数里。
     *
     * <p>取的是线程池自己的字段，不是刚才传进来的那几个数：这里做过归一化（核心数不超过上限、名字
     * 为空时给默认），登记传进来的原值会让读数与线程池对不上。</p>
     */
    private static void registerPoolValues(FrozenEffectiveSettings registry, String component,
                                           ThreadPoolTaskExecutor executor,
                                           String coreKey, String maxKey, String keepAliveKey,
                                           String prefixKey) {
        registry.register(coreKey, component, executor.getCorePoolSize());
        registry.register(maxKey, component, executor.getMaxPoolSize());
        registry.register(keepAliveKey, component, executor.getKeepAliveSeconds());
        registry.register(prefixKey, component, executor.getThreadNamePrefix());
    }

    @Bean
    public SchedulerBackpressureProbe schedulerBackpressureProbe(
            NodeWorkItemStore store,
            SchedulerStateStore stateStore,
            DualPoolDispatcher dispatcher,
            DualPoolSchedulerSettings settings,
            RunOwnershipGateway ownership) {
        // 上限按需取：这个值允许在运行期改，读数与协调回合看到的必须是同一个数。
        // 部署身份缺失时不拖垮指标抓取：本泳道两个字段显示为空（未知）。
        return new SchedulerBackpressureProbe(store, stateStore,
                () -> {
                    try {
                        return ownership.requireIdentity().deploymentId();
                    } catch (RuntimeException missingIdentity) {
                        return null;
                    }
                },
                settings::processLaneTag,
                dispatcher,
                () -> settings.perRunUnfinishedLimit().intValue(),
                // 不限模式下判定与容量行都跳过，读数里的本泳道暂停标记要报空，不能拿旧值冒充。
                () -> settings.capacityUnlimited());
    }

    @Bean
    public SchedulerCapacityMetrics schedulerCapacityMetrics(
            ObjectProvider<MeterRegistry> registryProvider,
            SchedulerPermitLedger permitLedger,
            SchedulerBackpressureProbe backpressureProbe) {
        SchedulerCapacityMetrics metrics = new SchedulerCapacityMetrics(
                registryProvider, permitLedger, backpressureProbe);
        metrics.register();
        return metrics;
    }

    private ThreadPoolTaskExecutor directHandoffExecutor(int corePoolSize,
                                                         int maxPoolSize,
                                                         int keepAliveSeconds,
                                                         String threadNamePrefix) {
        int normalizedMax = Math.max(1, maxPoolSize);
        int normalizedCore = Math.max(1, Math.min(corePoolSize, normalizedMax));
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(normalizedCore);
        executor.setMaxPoolSize(normalizedMax);
        // 排队只存在于可丢、可重复的提示队列里。物理线程池不能再藏一层任务。
        executor.setQueueCapacity(0);
        executor.setKeepAliveSeconds(Math.max(0, keepAliveSeconds));
        executor.setThreadNamePrefix(threadNamePrefix == null || threadNamePrefix.isBlank()
                ? "agent-dual-pool-"
                : threadNamePrefix);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(0);
        return executor;
    }
}
