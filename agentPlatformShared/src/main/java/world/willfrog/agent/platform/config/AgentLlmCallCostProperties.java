package world.willfrog.agent.platform.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 模型调用成本明细的启动绑定配置。
 *
 * <p>这里只放修改后需要重启才生效的清理调优参数。热读项（保留天数、清理停用开关）在
 * {@code agent-llm.json} 的 {@code agent.llmCallCost} 下，由 {@link AgentLlmCallCostSettings} 读取。</p>
 *
 * <p>清理调度键例外：{@code agent.llm-call-cost.cleanup.cron} 与
 * {@code agent.llm-call-cost.cleanup.zone} 不放在本类。Spring 的 {@code @Scheduled} 占位符解析
 * 只按精确键名查环境属性，所以这两个键只能写成短横线形式。</p>
 */
@Component
@ConfigurationProperties(prefix = "agent.llm-call-cost")
@Data
public class AgentLlmCallCostProperties {

    /** 到期清理任务参数。 */
    private Cleanup cleanup = new Cleanup();

    /**
     * 成本明细到期清理任务的启动绑定参数。
     *
     * <p>这里只包含调优字段，不包含调度用的 cron 与 zone。</p>
     */
    @Data
    public static class Cleanup {
        /** 每批处理行数，默认 1000。 */
        private int batchSize = 1000;

        /** 单次运行最多批次数，默认 2000。 */
        private int maxBatchesPerRun = 2000;

        /** 批次之间的短暂停顿（毫秒），默认 100。 */
        private long pauseMillis = 100L;

        /** 清理事务的 lock_timeout（锁等待超时，毫秒），默认 5000。 */
        private long lockTimeoutMs = 5000L;

        /** 清理事务的 statement_timeout（语句超时，毫秒），默认 30000。 */
        private long statementTimeoutMs = 30000L;
    }
}
