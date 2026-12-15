package world.willfrog.agent.platform.service;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptBodyType;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionBody;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class ToolDescriptionTextsTest {

    private AgentPromptTextReader hosted;

    @AfterEach
    void clearHostedReaderAndRunContext() {
        if (hosted != null) {
            ToolDescriptionTexts.detachHostedReader(hosted);
            hosted = null;
        }
        AgentContext.clear();
    }

    @Test
    void require_shouldLoadExecutePythonFromExistingAuthorityFile() {
        String fromIndex = ToolDescriptionTexts.require("executePython");
        String fromBatch = PromptBatchBodies.loadResource("prompts/python/execute_python_tool_description.txt")
                .replaceAll("\n+$", "");
        assertEquals(fromBatch, fromIndex);
        assertFalse(fromIndex.isBlank());
    }

    @Test
    void require_shouldFailWhenToolUnknown() {
        assertThrows(PromptConfigurationException.class, () -> ToolDescriptionTexts.require("notARealTool"));
    }

    @Test
    void require_shouldReadRootLockedDescriptionWhenRunIdPresent() {
        hosted = mock(AgentPromptTextReader.class, withSettings().mockMaker("mock-maker-inline"));
        AgentPromptTextReader.RootPrompts root = mock(
                AgentPromptTextReader.RootPrompts.class, withSettings().mockMaker("mock-maker-inline"));
        String fragment = "tool.description.getUsMarketNews";
        PromptVersionBody body = new PromptVersionBody(
                source(fragment), PromptBodyType.FIXED, "美股英文新闻说明\n\n", List.of());
        when(hosted.current()).thenReturn(root);
        when(hosted.read(eq(root), eq(Map.of(fragment, "TOOL_DESCRIPTION"))))
                .thenReturn(Map.of(fragment, body));
        ToolDescriptionTexts.attachHostedReader(hosted);
        AgentContext.setRunId("run-locked-v13");

        String text = ToolDescriptionTexts.require("getUsMarketNews");

        assertEquals("美股英文新闻说明", text);
        verify(hosted).current();
        verify(hosted).read(eq(root), eq(Map.of(fragment, "TOOL_DESCRIPTION")));
    }

    @Test
    void require_shouldKeepProcessDefaultWhenRunIdAbsent() {
        hosted = mock(AgentPromptTextReader.class, withSettings().mockMaker("mock-maker-inline"));
        ToolDescriptionTexts.attachHostedReader(hosted);

        String fromIndex = ToolDescriptionTexts.require("executePython");
        String fromBatch = PromptBatchBodies.loadResource("prompts/python/execute_python_tool_description.txt")
                .replaceAll("\n+$", "");
        assertEquals(fromBatch, fromIndex);
        verify(hosted, never()).current();
        verify(hosted, never()).read(any(), any());
    }

    @Test
    void require_shouldRethrowBlockedErrorAndNotFallBackWhenRootReadFails() {
        hosted = mock(AgentPromptTextReader.class, withSettings().mockMaker("mock-maker-inline"));
        ModelSendBlockedException blocked = new ModelSendBlockedException(
                ModelSendBlocked.PROMPT_UNREADABLE, "原根选择或正文读取未确认");
        when(hosted.current()).thenThrow(blocked);
        ToolDescriptionTexts.attachHostedReader(hosted);
        AgentContext.setRunId("run-locked-v13");

        ModelSendBlockedException thrown = assertThrows(
                ModelSendBlockedException.class, () -> ToolDescriptionTexts.require("executePython"));
        assertSame(blocked, thrown);
        verify(hosted, never()).read(any(), any());
    }

    private static PromptVersionSource source(String fragment) {
        return new PromptVersionSource(
                "beta", "platform-1", fragment, 1, "TOOL_DESCRIPTION", "sel-1", null, null,
                "agent.default_prompt_set", null, fragment, null);
    }
}
