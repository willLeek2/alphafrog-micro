package world.willfrog.agentlangchain.execution;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunMessage;
import world.willfrog.agent.platform.service.AgentContextCompressor;
import world.willfrog.agent.platform.service.AgentMessageService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 跟进上下文构建的失败即停行为自检。
 *
 * <p>压缩结果正文与来源正文不一致、或缺少来源对象时，构建必须抛出
 * {@link ModelSendBlockedException} 让模型发送停止；普通运行时异常只记录日志并退回空上下文，
 * 不能把两种情况混成同一种结果。</p>
 */
@ExtendWith(MockitoExtension.class)
class LangchainFollowUpContextSupportTest {

    @Mock
    private AgentMessageService messageService;

    @Mock
    private AgentContextCompressor contextCompressor;

    @Mock
    private AgentRunEventService eventService;

    @InjectMocks
    private LangchainFollowUpContextSupport support;

    @Test
    void resolve_blockedWhenCompressedTextDiffersFromSourcePrompt() {
        AgentRun run = run();
        AgentRunMessage message = mock(AgentRunMessage.class);
        when(eventService.extractUserGoal(null)).thenReturn("目标");
        when(messageService.findLatestUserMessage("run-1")).thenReturn(null);
        when(messageService.listMessages("run-1")).thenReturn(List.of(message));
        when(contextCompressor.buildCompressedContext(any(), anyString())).thenReturn(
                new AgentContextCompressor.ContextBuildResult("压缩正文", null,
                        PromptText.runtimeData("另一段正文")));

        assertThrows(ModelSendBlockedException.class, () -> support.resolve(run));
    }

    @Test
    void resolve_blockedWhenSourcePromptIsMissing() {
        AgentRun run = run();
        AgentRunMessage message = mock(AgentRunMessage.class);
        when(eventService.extractUserGoal(null)).thenReturn("目标");
        when(messageService.findLatestUserMessage("run-1")).thenReturn(null);
        when(messageService.listMessages("run-1")).thenReturn(List.of(message));
        when(contextCompressor.buildCompressedContext(any(), anyString())).thenReturn(
                new AgentContextCompressor.ContextBuildResult("压缩正文", null, null));

        assertThrows(ModelSendBlockedException.class, () -> support.resolve(run));
    }

    @Test
    void resolve_plainFailureFallsBackToEmptyContext() {
        AgentRun run = run();
        AgentRunMessage message = mock(AgentRunMessage.class);
        when(eventService.extractUserGoal(null)).thenReturn("目标");
        when(messageService.findLatestUserMessage("run-1")).thenReturn(null);
        when(messageService.listMessages("run-1")).thenReturn(List.of(message));
        when(contextCompressor.buildCompressedContext(any(), anyString()))
                .thenThrow(new IllegalStateException("压缩失败"));

        LangchainFollowUpContextSupport.ExecutionContext context = support.resolve(run);

        assertEquals("目标", context.userGoal());
        assertEquals("", context.dialogueContext());
    }

    private static AgentRun run() {
        AgentRun run = mock(AgentRun.class);
        when(run.getId()).thenReturn("run-1");
        when(run.getExt()).thenReturn(null);
        return run;
    }
}
