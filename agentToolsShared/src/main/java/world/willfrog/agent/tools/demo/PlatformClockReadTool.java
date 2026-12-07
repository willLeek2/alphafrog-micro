package world.willfrog.agent.tools.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 需求 01 第七步 P9 与 P19 演示用的只读内联工具（演示补丁，只用于验收，不合入 v1.5）。
 *
 * <p>这个工具刻意做成最小形态：没有外部依赖、不碰数据库、不碰沙箱，只返回服务器当前时间。
 * 它验证的是「新增一个只读工具在需求 01 的计数范围内只需要在 {@code AgentToolRegistry}
 * 登记一行」这一结论；工具自身的业务逻辑方法、目录装配、路由分支与说明正文都属于
 * 跨需求归属文件，在验收记录里单独列明，不计入需求 01 上限。</p>
 */
@Component
@Slf4j
public class PlatformClockReadTool {

    /** 工具名：与注册表登记、路由分支、说明正文三处保持同一个字符串。 */
    public static final String TOOL_NAME = "getPlatformClock";

    private final ObjectMapper objectMapper;

    @Autowired
    public PlatformClockReadTool(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * LangChain4j 暴露给模型的只读入口：返回带标签的服务器时间。
     *
     * <p>返回体与 ToolRouter 的通用信封一致，{@code ok} 为真时 {@code data} 带三个字段。</p>
     */
    @Tool
    public String getPlatformClock(String label) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("label", label == null ? "" : label);
        data.put("server_time_utc", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        data.put("server_epoch_ms", System.currentTimeMillis());
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("ok", true);
        envelope.put("tool", TOOL_NAME);
        envelope.put("data", data);
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception serializationFailure) {
            throw new IllegalStateException("服务器时间序列化失败", serializationFailure);
        }
    }
}
