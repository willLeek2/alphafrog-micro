package world.willfrog.agentlangchain.tooljob;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.tool-job")
public class ToolJobConfig {

    /**
     * 耐久恢复总开关，同时决定双池长工具发起前是否核验节点执行上下文。
     *
     * <p>false（默认）时对双池长工具失败关闭：没有开启启动恢复，就不允许外部任务先创建、
     * 后等着有人接手。true 时放开，并要求当前线程带着完整的工作项身份（运行编号、
     * 工作项编号、认领人）；缺少任一身份仍拒绝发起，避免外部任务已经创建、却没有
     * 可恢复的等待成员。</p>
     *
     * <p>Beta 部署的 docker-compose 默认把它设为 true，测试控制面也把它当作
     * 耐久恢复已开启的证据。</p>
     */
    private boolean durableRecoveryEnabled = false;

    public boolean isDurableRecoveryEnabled() { return durableRecoveryEnabled; }
    public void setDurableRecoveryEnabled(boolean durableRecoveryEnabled) {
        this.durableRecoveryEnabled = durableRecoveryEnabled;
    }

}
