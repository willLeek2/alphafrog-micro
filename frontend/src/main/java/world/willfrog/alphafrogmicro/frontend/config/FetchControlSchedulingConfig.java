package world.willfrog.alphafrogmicro.frontend.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

import java.util.concurrent.Executor;

/**
 * 抓取任务控制面的调度与派发线程配置。
 *
 * <p>这里开启 Spring 定时任务（{@code @EnableScheduling}），并把调度线程池固定为 4 个线程
 * （{@code fetchControlTaskScheduler}）：本需求新增的 {@code FetchAttemptRetryJob}、
 * {@code FetchLeaseRecoveryJob} 以及 common 模块原有的 {@code NacosConfigBridge} 都使用这个池。
 * 两个定时任务自身用「每秒 tick + 读当前热配置周期 + 单例防重叠」的方式控制实际执行间隔，
 * 所以周期参数修改后不需要重启即可生效。</p>
 *
 * <p>另外新增 {@code fetchControlCoordinatorExecutor}：批次派发的协调循环（等待并发容量、
 * 按任务间隔提交、等待一轮完成）在独立的小线程池里运行，把真正执行单任务派发（创建尝试、
 * 入队消息）的 {@code fetchJobDispatchExecutor} 与协调循环彻底分开，避免前实现在同一个线程池里
 * 阻塞等待自己提交的任务而卡死（死锁）。{@code fetchJobDispatchConfig} 里原来的线程池参数保持不变。</p>
 */
@Configuration
@EnableScheduling
public class FetchControlSchedulingConfig implements SchedulingConfigurer {

    @Bean(name = "fetchControlTaskScheduler")
    public ThreadPoolTaskScheduler fetchControlTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("fetch-ctrl-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        scheduler.initialize();
        return scheduler;
    }

    @Bean(name = "fetchControlCoordinatorExecutor")
    public Executor fetchControlCoordinatorExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("fetch-ctrl-coord-");
        executor.initialize();
        return executor;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar taskRegistrar) {
        taskRegistrar.setTaskScheduler(fetchControlTaskScheduler());
    }
}
