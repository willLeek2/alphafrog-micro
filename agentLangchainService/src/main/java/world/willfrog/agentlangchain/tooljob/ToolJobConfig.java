package world.willfrog.agentlangchain.tooljob;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.tool-job")
public class ToolJobConfig {

    /**
     * DUAL_POOL_V2 长工具发起前的节点执行上下文校验开关。
     *
     * <p>改为双池调度后，跨进程恢复扫描线程已经全部移除，这个开关不再决定是否注册
     * 扫描线程。它只控制一件事：发起长工具时是否要求当前线程带着完整的工作项身份
     * （运行编号、工作项编号、认领人）。false（默认）时跳过这道校验，由等待成员层
     * 判断发起资格；true 时缺少任一身份就拒绝发起，避免外部任务已经创建、却没有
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
