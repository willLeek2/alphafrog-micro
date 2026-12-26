package world.willfrog.alphafrogmicro.frontend.service.trace;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 运行轨迹专用只读库连接。空默认值让缺配置进入首次请求的不可用响应，不在启动时失败。
 */
@Data
@ConfigurationProperties(prefix = "alphafrog.datasource.agent-trace-read")
public class AgentRunTraceReadProperties {

    private String url = "";
    private String username = "";
    private String password = "";
}
