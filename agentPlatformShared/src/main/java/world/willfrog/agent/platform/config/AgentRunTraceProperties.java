package world.willfrog.agent.platform.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 运行轨迹长期留存的启动绑定配置。
 *
 * <p>这里只放修改后需要重启才生效的调优参数：写入服务队列与待写队列上限、保留窗口、停机等待，
 * 以及清理任务的批次与超时。热读项（保留天数、模型输出截断、原始请求响应与工具输出上限、
 * 清理停用开关）在 {@code agent-llm.json} 的 {@code agent.runTrace} 下，由
 * {@link AgentRunTraceSettings} 读取，不放在本类。</p>
 *
 * <p>属性前缀按 Spring Boot 约定写成 kebab-case {@code agent.run-trace}；宽松绑定同时接受
 * 配置里的 {@code agent.runTrace.*} 与 {@code agent.run-trace.*}，嵌套字段同样支持 camelCase
 * 与 kebab-case。</p>
 *
 * <p>清理调度键例外：{@code agent.run-trace.cleanup.cron} 与
 * {@code agent.run-trace.cleanup.zone} 不放在本类，也不参与宽松绑定。Spring 的
 * {@code @Scheduled} 占位符解析只按精确键名查环境属性，不做宽松绑定，所以这两个键只能写成
 * 短横线形式 {@code agent.run-trace.cleanup.cron} / {@code agent.run-trace.cleanup.zone}；
 * 写成驼峰 {@code agent.runTrace.cleanup.cron} 会静默回退到默认值（{@code 0 0 3 * * *} /
 * {@code Asia/Shanghai}）。清理任务通过 {@code @Value} 用同一组短横线占位符读取实际生效值并在
 * 启动日志中打印。其余清理调优字段（batchSize、maxBatchesPerRun、pauseMillis、lockTimeoutMs、
 * statementTimeoutMs）仍由本属性类绑定。</p>
 */
@Component
@ConfigurationProperties(prefix = "agent.run-trace")
@Data
public class AgentRunTraceProperties {

    /** 写入服务与待写队列参数。 */
    private Writer writer = new Writer();

    /** 到期清理任务参数。 */
    private Cleanup cleanup = new Cleanup();

    /** 写入服务（同步调用、后台写入线程池与进程内待写队列）的启动绑定参数。 */
    @Data
    public static class Writer {
        /** 写入线程任务队列按 UTF-8 字节计的上限，默认 64 MB。 */
        private long queueMaxBytes = 67_108_864L;

        /** 写入线程任务队列条数上限，默认 2000；与字节上限同时生效。 */
        private int queueMaxItems = 2000;

        /** 进程内待写/补写队列按字节计的上限，默认 64 MB。 */
        private long pendingMaxBytes = 67_108_864L;

        /** 进程内待写/补写队列条数上限，默认 1000；与字节上限同时生效。 */
        private int pendingMaxItems = 1000;

        /** 原始请求响应负载在进程内待写队列保留的最长时间（小时），默认 2。 */
        private int pendingRetentionHoursRawHttp = 2;

        /** 其余内容类型负载在进程内待写队列保留的最长时间（小时），默认 24。 */
        private int pendingRetentionHoursOther = 24;

        /** 优雅停机等待已接受写入任务完成的最长秒数，默认 30。 */
        private int shutdownAwaitSeconds = 30;
    }

    /**
     * 运行轨迹到期清理任务的启动绑定参数。
     *
     * <p>这里只包含调优字段，不包含调度用的 cron 与 zone：那两个键由清理任务直接通过
     * {@code @Scheduled} / {@code @Value} 的短横线占位符读取，不经过本属性类的宽松绑定。
     * 详见类注释。</p>
     */
    @Data
    public static class Cleanup {
        /** 每批删除行数，默认 1000。 */
        private int batchSize = 1000;

        /** 单次运行最多批次数，默认 2000；达到上限时记录剩余到期行数 remainingDueRows。 */
        private int maxBatchesPerRun = 2000;

        /** 批次之间的短暂停顿（毫秒），默认 100。 */
        private long pauseMillis = 100L;

        /** 清理事务的 lock_timeout（锁等待超时，毫秒），默认 5000。 */
        private long lockTimeoutMs = 5000L;

        /** 清理事务的 statement_timeout（语句超时，毫秒），默认 30000。 */
        private long statementTimeoutMs = 30000L;
    }
}
