package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.input.PromptMessage;
import world.willfrog.agent.platform.input.PromptMessageCodec;
import world.willfrog.alphafrogmicro.common.racing.input.ModelInputSource;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 旧分段检查点的来源兼容自检。
 *
 * <p>升级前写入的检查点会给应用指令消息带 {@code promptSource}（系统消息、用户目标、
 * 带来源的工具结果）。读取方向必须保持原样可解码：应用指令仍带具体版本来源，运行数据仍为空来源，
 * 不能因为新写入的工具结果改成了运行数据，就把旧检查点判成损坏。</p>
 */
class LegacyCheckpointCompatibilityTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void legacyCheckpointWithAttributedMessagesStillDecodes() {
        PromptVersionSource source = new PromptVersionSource("legacy-env", "legacy-scope",
                "legacy-prompt", 3, "legacy-purpose", null, null, null, null, null, null, null);
        ArrayNode messages = PromptMessageCodec.write(List.of(
                PromptMessage.application(SystemMessage.from("系统提示"), List.of(source)),
                PromptMessage.application(UserMessage.from("用户目标"), List.of(source)),
                PromptMessage.application(
                        ToolExecutionResultMessage.from("call-a", "getStockDaily", "旧的内联工具结果"),
                        List.of(source)),
                PromptMessage.runtimeData(
                        ToolExecutionResultMessage.from("call-b", "searchStock", "旧的运行数据工具结果"))));

        ObjectNode checkpoint = objectMapper.createObjectNode();
        checkpoint.put("modelTurn", 1);
        checkpoint.putNull("resumeGroupTurn");
        checkpoint.put("toolCallsUsed", 2);
        checkpoint.set("messages", messages);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.set(NodeSegmentCheckpoint.FIELD, checkpoint);

        assertThat(payload.toString())
                .as("构造出来的确实是升级前带来源字段的检查点")
                .contains("\"promptSource\"");

        NodeSegmentCheckpoint read = NodeSegmentCheckpoint.read(payload);

        assertThat(read).isNotNull();
        assertThat(read.modelTurn()).isEqualTo(1);
        assertThat(read.resumeGroupTurn()).isNull();
        assertThat(read.toolCallsUsed()).isEqualTo(2);
        assertThat(read.snapshot()).extracting(PromptMessage::origin).containsExactly(
                PromptMessage.Origin.APPLICATION_INSTRUCTION,
                PromptMessage.Origin.APPLICATION_INSTRUCTION,
                PromptMessage.Origin.APPLICATION_INSTRUCTION,
                PromptMessage.Origin.RUNTIME_DATA);
        assertThat(read.snapshot().get(0).sources()).hasSize(1);
        assertThat(read.snapshot().get(0).sources().get(0).promptId()).isEqualTo("legacy-prompt");
        assertThat(read.snapshot().get(2).sources()).hasSize(1);
        assertThat(read.snapshot().get(3).sources()).isEmpty();
        assertThat(read.modelInputSources().parts()).extracting(ModelInputSource::origin).containsExactly(
                ModelInputSource.Origin.APPLICATION_INSTRUCTION,
                ModelInputSource.Origin.APPLICATION_INSTRUCTION,
                ModelInputSource.Origin.APPLICATION_INSTRUCTION,
                ModelInputSource.Origin.RUNTIME_DATA);
    }
}
