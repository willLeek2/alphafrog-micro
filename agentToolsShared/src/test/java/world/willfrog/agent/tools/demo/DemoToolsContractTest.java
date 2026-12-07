package world.willfrog.agent.tools.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求 01 第七步 P9/P19 演示工具的最小契约（演示补丁，只用于验收）。
 *
 * <p>只覆盖不依赖 Spring 与沙箱的失败关闭与返回信封；异步派发链路在独立测试泳道做端到端验证。</p>
 */
class DemoToolsContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clearContext() {
        AgentContext.clear();
    }

    @Test
    void platformClockReturnsStandardEnvelopeWithLabel() throws Exception {
        PlatformClockReadTool tool = new PlatformClockReadTool(objectMapper);

        JsonNode root = objectMapper.readTree(tool.getPlatformClock("demo-label"));

        assertTrue(root.path("ok").asBoolean());
        assertEquals(PlatformClockReadTool.TOOL_NAME, root.path("tool").asText());
        assertEquals("demo-label", root.path("data").path("label").asText());
        assertTrue(root.path("data").path("server_epoch_ms").asLong() > 0L);
        assertFalse(root.path("data").path("server_time_utc").asText().isBlank());
    }

    @Test
    void sandboxEchoWithoutWaitGroupMemberFailsClosed() throws Exception {
        SandboxEchoTool tool = new SandboxEchoTool(objectMapper);

        JsonNode root = objectMapper.readTree(tool.executeSandboxEcho("hello", 30));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("WAIT_GROUP_MEMBER_REQUIRED", root.path("error").path("code").asText(),
                "没有等待成员上下文时必须失败关闭，不能降级成同步轮询");
    }
}
