package world.willfrog.agent.platform.entity;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内容类型英文短码与数据库 CHECK 约束一一对应，防止 Java 枚举与迁移脚本漂移。
 */
class AgentRunTraceContentTypeTest {

    @Test
    void exposesExactlyTheSixDatabaseCodes() {
        List<String> codes = Arrays.stream(AgentRunTraceContentType.values())
                .map(AgentRunTraceContentType::code)
                .toList();
        assertThat(codes).containsExactly(
                "PROMPT", "REASONING", "MODEL_OUTPUT", "TOOL_PARAMS", "TOOL_OUTPUT", "RAW_HTTP");
    }

    @Test
    void parsesStoredCodeAndRejectsUnknownValues() {
        for (AgentRunTraceContentType type : AgentRunTraceContentType.values()) {
            assertThat(AgentRunTraceContentType.fromCode(type.code())).isSameAs(type);
        }
        assertThatThrownBy(() -> AgentRunTraceContentType.fromCode("prompt"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentRunTraceContentType.fromCode("UNKNOWN"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentRunTraceContentType.fromCode(null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
