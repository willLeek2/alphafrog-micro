package world.willfrog.agentlangchain.execution;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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

    @BeforeEach
    void passthroughModelVisibleGoal() {
        lenient().when(eventService.assembleModelVisibleGoal(nullable(String.class), nullable(String.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void userGoal_chineseStrategyIncludesFormattedInitialParamsWithoutMutatingExt() {
        String chinese = "按季度把沪深300成分股等权再平衡一次。";
        String ext = "{\"user_goal\":\"" + chinese + "\","
                + "\"context_json\":{\"scenario\":\"portfolio_rule_backtest\"},"
                + "\"backtest_initial_dataset\":{\"normalized\":{"
                + "\"startDate\":\"2020-01-01\",\"endDate\":\"2024-12-31\","
                + "\"priceMode\":\"hl_avg\",\"commissionRate\":0.00025,\"cash\":\"100000.00\"}}}";
        String assembled = chinese + "\n\n【期初表单参数（只读，已挂载为运行级数据集编号 1："
                + "00_backtest_initial_state.json）】\n回测开始日：2020-01-01";
        AgentRun run = mock(AgentRun.class);
        when(run.getId()).thenReturn("run-1");
        when(run.getExt()).thenReturn(ext);
        when(eventService.extractUserGoal(ext)).thenReturn(chinese);
        when(eventService.assembleModelVisibleGoal(eq(chinese), eq(ext))).thenReturn(assembled);
        when(messageService.findLatestUserMessage("run-1")).thenReturn(null);

        String visible = support.userGoal(run);

        assertTrue(visible.contains(chinese));
        assertTrue(visible.contains("00_backtest_initial_state.json"));
        assertTrue(visible.contains("2020-01-01"));
        assertEquals(chinese, eventService.extractUserGoal(ext));
        assertEquals(ext, run.getExt());
        verify(run, never()).setExt(anyString());
        assertFalse(visible.equals(chinese));
    }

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
