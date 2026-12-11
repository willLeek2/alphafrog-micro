package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.input.PromptMessage;
import world.willfrog.agent.platform.input.PromptMessageCodec;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.alphafrogmicro.common.racing.input.ModelInputScope;
import world.willfrog.alphafrogmicro.common.racing.input.ModelInputSource;
import world.willfrog.alphafrogmicro.common.racing.input.ModelInputSources;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 成员结果恢复的来源兼容自检。
 *
 * <p>覆盖三种载荷：本步新写入的成员结果（不带任何来源属性）、升级前写入且带运行数据来源属性的
 * 旧成员结果、以及带应用指令来源属性的旧成员结果。三者在恢复分段里都必须把结果正文按运行数据
 * 交回模型——成员结果不再读取 {@code alphafrog.promptSourceJson}，也不会因为属性内容不同而拒发。</p>
 */
class MemberResultRecoverySourceCompatTest extends DualPoolWaitGroupNodeExecutorTestSupport {

    @Test
    void newPayloadWithoutSourceAttributeRecoversAsRuntimeData() {
        String payload = WaitMemberResultPayload.encode(objectMapper, "executePython", "call-a", true,
                "行情结果", Map.of(), 1024 * 1024);
        assertThat(payload)
                .as("新写入的成员结果载荷不再携带提示词来源属性")
                .doesNotContain(PromptMessageCodec.SOURCE_ATTRIBUTE_KEY);

        assertRecoveredAsRuntimeData(payload, "行情结果");
    }

    @Test
    void legacyPayloadWithRuntimeDataSourceAttributeStillRecovers() throws Exception {
        ObjectNode legacy = (ObjectNode) objectMapper.readTree(
                WaitMemberResultPayload.encode(objectMapper, "executePython", "call-a", true,
                        "行情结果", Map.of(), 1024 * 1024));
        legacy.put(PromptMessageCodec.SOURCE_ATTRIBUTE_KEY,
                "{\"origin\":\"RUNTIME_DATA\",\"sources\":[]}");

        assertRecoveredAsRuntimeData(legacy.toString(), "行情结果");
    }

    @Test
    void legacyPayloadWithApplicationInstructionAttributeIsStillRecoveredAsRuntimeData() throws Exception {
        PromptVersionSource oldSource = new PromptVersionSource("legacy-env", "legacy-scope",
                "legacy-prompt", 1, "legacy-purpose", null, null, null, null, null, null, null);
        Map<String, Object> attributes = PromptMessageCodec.sourceAttributes(
                PromptMessage.Origin.APPLICATION_INSTRUCTION, List.of(oldSource));

        ObjectNode legacy = (ObjectNode) objectMapper.readTree(
                WaitMemberResultPayload.encode(objectMapper, "executePython", "call-a", true,
                        "行情结果", Map.of(), 1024 * 1024));
        legacy.put(PromptMessageCodec.SOURCE_ATTRIBUTE_KEY,
                String.valueOf(attributes.get(PromptMessageCodec.SOURCE_ATTRIBUTE_KEY)));

        assertRecoveredAsRuntimeData(legacy.toString(), "行情结果");
    }

    private void assertRecoveredAsRuntimeData(String resultJson, String expectedText) {
        // 第一段：交给后台一个异步工具，留下一个等待组。
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        dispatcher.pendingByCallId.put("call-a", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a", dispatchProof(RUN_ID + ":call-a:1", "task-a")));
        DualPoolWaitGroupNodeExecutor.Outcome first = executor.executeSegment(firstSegment(List.of()));
        assertThat(first).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Suspended.class,
                suspended -> assertThat(suspended.memberCount()).isEqualTo(1));
        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) first).groupId();

        // 成员用给定的载荷收尾，恢复分段随后把结果交回模型。
        Long notificationId = store.completeMember(new MemberCompletionRequest(groupId, "call-a",
                WaitMemberState.SUCCEEDED, resultJson, null, GENERATION, 0L, 0L)).notificationId();
        assertThat(notificationId).as("唯一的成员收尾后整组齐备").isNotNull();
        assertThat(store.consumeRecovery(notificationId, "test-dispatcher", 0L, "test-owner", 1L).succeeded())
                .isTrue();

        AtomicReference<ModelInputSources> sentSources = new AtomicReference<>();
        model.beforeReply = () -> sentSources.set(ModelInputScope.currentRequired().sources());
        model.enqueue(AiMessage.from("汇总完成"));
        DualPoolWaitGroupNodeExecutor.Outcome second = executor.executeSegment(
                segment(segmentIdentity(1), nextPayload(0, 0)));
        assertThat(second).isInstanceOf(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class);

        List<ChatMessage> request = model.lastRequest();
        int toolResultIndex = -1;
        for (int index = 0; index < request.size(); index++) {
            if (request.get(index) instanceof ToolExecutionResultMessage tool
                    && "call-a".equals(tool.id())) {
                toolResultIndex = index;
                assertThat(tool.text()).as("恢复后的工具结果正文与成员结果一致").isEqualTo(expectedText);
            }
        }
        assertThat(toolResultIndex).as("恢复后的请求里必须有这条工具结果").isGreaterThanOrEqualTo(0);

        ModelInputSources sources = sentSources.get();
        assertThat(sources).as("发送前登记的来源快照").isNotNull();
        String pointer = "/messages/" + toolResultIndex;
        ModelInputSource toolSource = sources.parts().stream()
                .filter(part -> pointer.equals(part.jsonPointer()))
                .findFirst().orElseThrow(() -> new AssertionError("工具结果位置没有来源登记：" + pointer));
        assertThat(toolSource.origin())
                .as("成员结果按运行数据交回模型，不按应用指令登记")
                .isEqualTo(ModelInputSource.Origin.RUNTIME_DATA);
        assertThat(toolSource.versions()).isEmpty();

        ModelInputSource systemSource = sources.parts().stream()
                .filter(part -> "/messages/0".equals(part.jsonPointer()))
                .findFirst().orElseThrow();
        assertThat(systemSource.origin())
                .as("系统提示词仍按应用指令登记来源")
                .isEqualTo(ModelInputSource.Origin.APPLICATION_INSTRUCTION);
        assertThat(systemSource.versions()).isNotEmpty();
    }
}
