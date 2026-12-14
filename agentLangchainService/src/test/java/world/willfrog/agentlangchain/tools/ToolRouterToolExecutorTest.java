package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.dataanalysis.ExternalToolJobPendingException;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.dataanalysis.ToolJobInjectedInterruption;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agentlangchain.config.LangchainToolConcurrencyThrottle;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agentlangchain.execution.RootTreeCallBudget;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * {@link ToolRouterToolExecutor} 的单元测试：验证 tool call 事件发射行为。
 */
@ExtendWith(MockitoExtension.class)
class ToolRouterToolExecutorTest {

    @Mock
    private ToolRouter toolRouter;

    @Mock
    private AgentRunEventService eventService;

    @Mock
    private ToolJobDispatchStore pythonSandboxDispatchStore;

    private ObjectMapper objectMapper;
    private ToolRouterToolExecutor executor;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        executor = new ToolRouterToolExecutor(toolRouter, objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60),
                pythonSandboxDispatchStore);
        // 设置 AgentContext
        AgentContext.setRunId("run-123");
        AgentContext.setUserId("user-456");
        LangchainRepeatedToolCallContext.clear();
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
        LangchainRepeatedToolCallContext.clear();
    }

    @Test
    void typedResultRetainsRouterBusinessStatusWithoutInterpretingItsOutput() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-typed").name("loadToolGuide").arguments("{}").build();
        // 正文故意与业务状态不一致，证明执行器服从路由器已有判断，不重新猜测工具 JSON。
        when(toolRouter.invokeWithMeta("loadToolGuide", Map.of())).thenReturn(
                ToolRouter.ToolInvocationResult.builder().output("{\"ok\":false}").success(true).build(),
                ToolRouter.ToolInvocationResult.builder().output("业务拒绝完整正文").success(false).build());

        ToolRouterToolExecutor.InvocationResult successful = executor.executeWithResult(request, null);
        assertTrue(successful.success());
        assertEquals("{\"ok\":false}", successful.output());
        ToolRouterToolExecutor.InvocationResult refused = executor.executeWithResult(request, null);
        assertFalse(refused.success());
        assertEquals("业务拒绝完整正文", refused.output());
    }

    @Test
    void execute_successfulToolCall_emitsStartedAndFinishedWithAttribution() {
        AgentContext.setPhase("linear_execution");
        AgentContext.setStage("todo_execution");
        AgentContext.setTodoContext("todo-1", 1);
        AgentContext.setWorkflow("linear");
        // Given
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-1")
                .name("getStockInfo")
                .arguments("{\"symbol\":\"000001.SZ\"}")
                .build();

        ToolRouter.ToolInvocationResult result = ToolRouter.ToolInvocationResult.builder()
                .output("{\"price\":10.5}")
                .success(true)
                .durationMs(100L)
                .build();

        when(toolRouter.invokeWithMeta("getStockInfo", Map.of("symbol", "000001.SZ")))
                .thenReturn(result);

        // When
        String output = executor.execute(request, null);

        // Then
        assertEquals("{\"price\":10.5}", output);

        // Verify TOOL_CALL_STARTED
        ArgumentCaptor<Map<String, Object>> startedPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_STARTED"), startedPayloadCaptor.capture());
        Map<String, Object> startedPayload = startedPayloadCaptor.getValue();
        assertEquals("tool-call-1", startedPayload.get("tool_call_id"));
        assertEquals("getStockInfo", startedPayload.get("tool_name"));
        assertEquals(Map.of("symbol", "000001.SZ"), startedPayload.get("arguments"));
        assertEquals("linear_execution", startedPayload.get("phase"));
        assertEquals("todo-1", startedPayload.get("todo_id"));
        assertEquals(1, startedPayload.get("todo_sequence"));
        assertEquals("linear", startedPayload.get("workflow"));

        // Verify TOOL_CALL_FINISHED
        ArgumentCaptor<Map<String, Object>> finishedPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), finishedPayloadCaptor.capture());
        Map<String, Object> finishedPayload = finishedPayloadCaptor.getValue();
        assertEquals("tool-call-1", finishedPayload.get("tool_call_id"));
        assertEquals(startedPayload.get("tool_call_id"), finishedPayload.get("tool_call_id"));
        assertEquals("getStockInfo", finishedPayload.get("tool_name"));
        assertEquals(Map.of("symbol", "000001.SZ"), finishedPayload.get("arguments"));
        assertEquals(true, finishedPayload.get("success"));
        assertEquals("{\"price\":10.5}", finishedPayload.get("result_preview"));
        assertNotNull(finishedPayload.get("duration_ms"));
        assertTrue((Long) finishedPayload.get("duration_ms") >= 0);
        assertEquals("todo-1", finishedPayload.get("todo_id"));
        assertEquals("linear", finishedPayload.get("workflow"));
    }

    @Test
    void execute_missingRequestId_generatesSameToolCallIdForStartAndFinish() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("getStockInfo")
                .arguments("{\"symbol\":\"000001.SZ\"}")
                .build();

        ToolRouter.ToolInvocationResult result = ToolRouter.ToolInvocationResult.builder()
                .output("{\"price\":10.5}")
                .success(true)
                .durationMs(100L)
                .build();

        when(toolRouter.invokeWithMeta("getStockInfo", Map.of("symbol", "000001.SZ")))
                .thenReturn(result);

        executor.execute(request, null);

        ArgumentCaptor<Map<String, Object>> startedPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Map<String, Object>> finishedPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_STARTED"), startedPayloadCaptor.capture());
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), finishedPayloadCaptor.capture());
        Object startedId = startedPayloadCaptor.getValue().get("tool_call_id");
        Object finishedId = finishedPayloadCaptor.getValue().get("tool_call_id");
        assertNotNull(startedId);
        assertEquals(startedId, finishedId);
    }

    @Test
    void execute_failedToolCall_emitsFinishedWithSuccessFalse() {
        // Given
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("getStockInfo")
                .arguments("{\"symbol\":\"INVALID\"}")
                .build();

        when(toolRouter.invokeWithMeta("getStockInfo", Map.of("symbol", "INVALID")))
                .thenThrow(new RuntimeException("API timeout"));

        // When
        String output = executor.execute(request, null);

        // Then
        // 普通异常按结构化失败信封返回：码 TOOL_INVOCATION_ERROR、类别上游或系统故障，
        // 原始异常消息保留在 message（原裸文本预期随信封化按需求变更）。
        assertTrue(output.contains("\"code\":\"TOOL_INVOCATION_ERROR\""));
        assertTrue(output.contains("\"category\":\"UPSTREAM_OR_SYSTEM\""));
        assertTrue(output.contains("API timeout"));

        // Verify TOOL_CALL_STARTED still emitted
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_STARTED"), any());

        // Verify TOOL_CALL_FINISHED with success=false
        ArgumentCaptor<Map<String, Object>> finishedPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), finishedPayloadCaptor.capture());
        Map<String, Object> finishedPayload = finishedPayloadCaptor.getValue();
        assertEquals("getStockInfo", finishedPayload.get("tool_name"));
        assertEquals(false, finishedPayload.get("success"));
        // result_preview 现在是结构化失败信封（码/类别/原始消息），不再是裸文本。
        String preview = String.valueOf(finishedPayload.get("result_preview"));
        assertTrue(preview.contains("TOOL_INVOCATION_ERROR"));
        assertTrue(preview.contains("API timeout"));
    }

    @Test
    void execute_pendingToolCall_rethrowsWithoutFinishedEvent() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-pending")
                .name("executePython")
                .arguments("{\"code\":\"print(1)\"}")
                .build();
        ExternalToolJobPendingException pending =
                new ExternalToolJobPendingException("run-123", "tool-call-pending", 1, "external job pending");
        when(toolRouter.invokeWithMeta("executePython", Map.of("code", "print(1)"))).thenThrow(pending);

        ExternalToolJobPendingException thrown = assertThrows(
                ExternalToolJobPendingException.class,
                () -> executor.execute(request, null));

        assertSame(pending, thrown);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_STARTED"), any());
        verify(eventService, never()).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), any());
        verify(eventService, never()).appendOnce(anyString(), anyString(), anyString(), anyString(), any());
        verify(pythonSandboxDispatchStore).isInvocationBlocked("run-123");
        verifyNoMoreInteractions(pythonSandboxDispatchStore);
    }

    @Test
    void execute_injectedInterruption_rethrowsWithoutFinishedEvent() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-fault")
                .name("executePython")
                .arguments("{\"code\":\"print(1)\"}")
                .build();
        ToolJobInjectedInterruption interruption =
                new ToolJobInjectedInterruption("scenario-1", "BEFORE_SANDBOX_SUBMIT");
        when(toolRouter.invokeWithMeta("executePython", Map.of("code", "print(1)")))
                .thenThrow(interruption);

        assertSame(interruption, assertThrows(ToolJobInjectedInterruption.class,
                () -> executor.execute(request, null)));

        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_STARTED"), any());
        verify(eventService, never()).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), any());
    }

    @Test
    void execute_missingContext_skipsEventEmission() {
        // Given: clear context
        AgentContext.clear();

        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("getStockInfo")
                .arguments("{\"symbol\":\"000001.SZ\"}")
                .build();

        ToolRouter.ToolInvocationResult result = ToolRouter.ToolInvocationResult.builder()
                .output("{\"price\":10.5}")
                .success(true)
                .durationMs(100L)
                .build();

        when(toolRouter.invokeWithMeta("getStockInfo", Map.of("symbol", "000001.SZ")))
                .thenReturn(result);

        // When
        String output = executor.execute(request, null);

        // Then: tool still executed
        assertEquals("{\"price\":10.5}", output);

        // But no events emitted
        verifyNoInteractions(eventService);
    }

    @Test
    void execute_largeOutput_resultPreviewTruncated() {
        // Given
        String largeOutput = "x".repeat(2000);

        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("getStockInfo")
                .arguments("{}")
                .build();

        ToolRouter.ToolInvocationResult result = ToolRouter.ToolInvocationResult.builder()
                .output(largeOutput)
                .success(true)
                .durationMs(100L)
                .build();

        when(toolRouter.invokeWithMeta("getStockInfo", Map.of()))
                .thenReturn(result);

        // When
        executor.execute(request, null);

        // Then
        ArgumentCaptor<Map<String, Object>> finishedPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), finishedPayloadCaptor.capture());
        Map<String, Object> finishedPayload = finishedPayloadCaptor.getValue();
        String preview = (String) finishedPayload.get("result_preview");
        assertTrue(preview.length() < largeOutput.length());
        assertTrue(preview.endsWith("... (truncated, length=2000)"));
        // 核心范围：预览正文 + 截断后缀总长度不超过 OUTPUT_PREVIEW_MAX_CHARS + 后缀长度
        assertTrue(preview.length() <= 500 + "... (truncated, length=2000)".length(),
                "Preview should not exceed OUTPUT_PREVIEW_MAX_CHARS + suffix");
    }

    @Test
    void successfulMarketDatasetResultDoesNotReceiveFailureRetryHint() {
        Map<String, Object> arguments = Map.of(
                "tsCode", "000300.SH", "startDate", "20230101", "endDate", "20230110");
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("market-dataset-call")
                .name("getIndexDaily")
                .arguments("{\"tsCode\":\"000300.SH\",\"startDate\":\"20230101\",\"endDate\":\"20230110\"}")
                .build();
        String successfulOutput = "{\"ok\":true,\"tool\":\"getIndexDaily\",\"data\":{"
                + "\"rows\":6,\"dataset_id\":\"run-123-index-prices\","
                + "\"dataset_ids\":[\"run-123-index-prices\"]},\"error\":null}";
        when(toolRouter.invokeWithMeta("getIndexDaily", arguments)).thenReturn(
                ToolRouter.ToolInvocationResult.builder()
                        .output(successfulOutput).success(true).build());

        ToolRouterToolExecutor.InvocationResult result = executor.executeWithResult(request, null);

        assertTrue(result.success());
        assertEquals(successfulOutput, result.output(),
                "成功取数的标准 JSON 应原样返回，不能被追加缺少数据集编号的失败提示");
        assertFalse(result.output().contains("_retry_hint_"));
    }

    @Test
    void execute_pythonCallWithRunLevelIdsUnavailableError_appendsRunLevelRetryHint() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("executePython")
                .arguments("{\"dataset_ids\":\"1\",\"code\":\"print(1)\"}")
                .build();

        String failureOutput = "RUN_LEVEL_IDS_UNAVAILABLE: Agent run-level dataset ids require an active run and AgentRunDatasetRegistry";
        ToolRouter.ToolInvocationResult result = ToolRouter.ToolInvocationResult.builder()
                .output(failureOutput)
                .success(false)
                .durationMs(100L)
                .build();

        when(toolRouter.invokeWithMeta("executePython", Map.of("dataset_ids", "1", "code", "print(1)")))
                .thenReturn(result);

        String output = executor.execute(request, null);

        assertTrue(output.contains(failureOutput));
        assertTrue(output.contains("_retry_hint_"));
        assertTrue(output.contains("run-level"));
        assertTrue(output.contains("listMyData"));
        assertTrue(output.contains("dataset_ids"));
        assertTrue(output.contains("manifest_ids"));
        assertTrue(output.contains("RUN_LEVEL_IDS_UNAVAILABLE"));
        assertTrue(output.contains("do not keep retrying the same raw ids"));
    }

    @Test
    void execute_blockedModelSendPropagatesInsteadOfBecomingToolFailureEnvelope() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-blocked")
                .name("getStockInfo")
                .arguments("{}")
                .build();
        ModelSendBlockedException blocked = new ModelSendBlockedException(
                ModelSendBlocked.PROMPT_SOURCE_MISSING, "提示词读取失败");
        when(toolRouter.invokeWithMeta("getStockInfo", Map.of())).thenThrow(blocked);

        ModelSendBlockedException thrown = assertThrows(ModelSendBlockedException.class,
                () -> executor.executeWithResult(request, null));

        assertSame(blocked, thrown, "阻止发送的异常必须原样向上抛出，不能被收成普通工具失败");
    }

    @Test
    void wrappedBlockedFailureIsRethrownInsteadOfFailureEnvelope() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-blocked-wrapped")
                .name("getStockInfo")
                .arguments("{\"symbol\":\"000001.SZ\"}")
                .build();
        // 批量工具在工作线程里抛出的阻止异常经 CompletableFuture.join() 包装后到达执行器。
        ModelSendBlockedException blocked = new ModelSendBlockedException(
                ModelSendBlocked.PROMPT_SOURCE_MISSING, "批量行情读取政策失败");
        when(toolRouter.invokeWithMeta("getStockInfo", Map.of("symbol", "000001.SZ")))
                .thenThrow(new CompletionException(blocked));

        ModelSendBlockedException thrown = assertThrows(ModelSendBlockedException.class,
                () -> executor.executeWithResult(request, null));

        assertEquals(ModelSendBlocked.PROMPT_SOURCE_MISSING, thrown.code(),
                "按原因链识别出的发送阻止原因码必须保留");
    }

    @Test
    void ordinaryFailureStillBecomesToolInvocationErrorEnvelope() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-ordinary-failure")
                .name("getStockInfo")
                .arguments("{\"symbol\":\"000001.SZ\"}")
                .build();
        when(toolRouter.invokeWithMeta("getStockInfo", Map.of("symbol", "000001.SZ")))
                .thenThrow(new IllegalStateException("boom"));

        ToolRouterToolExecutor.InvocationResult result = executor.executeWithResult(request, null);

        assertFalse(result.success());
        assertTrue(result.output().contains("TOOL_INVOCATION_ERROR"));
    }

    @Test
    void perToolBudgetExceededDoesNotAbortSiblingTool() {
        RootTreeCallBudget treeBudget = mock(RootTreeCallBudget.class);
        when(treeBudget.tryConsumePerTool(eq("run-123"), eq("searchWeb"), anyString()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);
        when(treeBudget.tryConsumePerTool(eq("run-123"), eq("getStockInfo"), anyString()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED);
        when(toolRouter.invokeWithMeta(eq("getStockInfo"), anyMap())).thenReturn(
                ToolRouter.ToolInvocationResult.builder().output("{\"ok\":true}").success(true).executed(true).build());
        ToolRouterToolExecutor budgeted = new ToolRouterToolExecutor(toolRouter, objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60), pythonSandboxDispatchStore, null, treeBudget);

        ToolRouterToolExecutor.InvocationResult exceeded = budgeted.executeWithResult(
                ToolExecutionRequest.builder().id("c1").name("searchWeb").arguments("{}").build(), null);
        ToolRouterToolExecutor.InvocationResult sibling = budgeted.executeWithResult(
                ToolExecutionRequest.builder().id("c2").name("getStockInfo").arguments("{}").build(), null);

        assertFalse(exceeded.success());
        assertTrue(exceeded.output().contains(UserCapabilities.TOOL_CALL_BUDGET_EXCEEDED));
        assertTrue(sibling.success());
        verify(toolRouter, never()).invokeWithMeta(eq("searchWeb"), anyMap());
        verify(toolRouter).invokeWithMeta(eq("getStockInfo"), anyMap());
        verify(treeBudget, never()).releasePerTool(eq("run-123"), eq("searchWeb"), anyString());
    }

    @Test
    void searchWebEventsCarryChineseDisplayNameAndSummary() {
        AgentContext.setPhase("dual_pool_node_execution");
        AgentContext.setStage("todo_execution");
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-search")
                .name("searchWeb")
                .arguments("{\"query\":\"新能源汽车产业链\"}")
                .build();
        when(toolRouter.invokeWithMeta(eq("searchWeb"), anyMap())).thenReturn(
                ToolRouter.ToolInvocationResult.builder()
                        .output("{\"ok\":true,\"data\":{\"hits\":[{},{},{}]}}")
                        .success(true).durationMs(50L).executed(true).build());

        executor.executeWithResult(request, null);

        ArgumentCaptor<Map<String, Object>> started = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_STARTED"), started.capture());
        assertEquals("网页搜索", started.getValue().get("tool_display_name"));
        assertEquals("正在搜索「新能源汽车产业链」", started.getValue().get("display_summary"));

        ArgumentCaptor<Map<String, Object>> finished = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), finished.capture());
        assertEquals("网页搜索", finished.getValue().get("tool_display_name"));
        assertEquals("网页搜索「新能源汽车产业链」，命中 3 条外部资讯",
                finished.getValue().get("display_summary"));
    }

    @Test
    void budgetExceededFinishedEventCarriesZeroCreditsAndBudgetSummary() {
        RootTreeCallBudget treeBudget = mock(RootTreeCallBudget.class);
        when(treeBudget.tryConsumePerTool(eq("run-123"), eq("searchWeb"), anyString()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);
        ToolRouterToolExecutor budgeted = new ToolRouterToolExecutor(toolRouter, objectMapper, eventService,
                new LangchainToolConcurrencyThrottle(false, 20, 60), pythonSandboxDispatchStore, null, treeBudget);

        budgeted.executeWithResult(
                ToolExecutionRequest.builder().id("c-budget").name("searchWeb").arguments("{\"query\":\"q\"}").build(),
                null);

        ArgumentCaptor<Map<String, Object>> finished = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), finished.capture());
        Map<String, Object> payload = finished.getValue();
        assertEquals("网页搜索", payload.get("tool_display_name"));
        assertEquals("单个工具的调用次数上限已用满，已跳过", payload.get("display_summary"));
        assertEquals(0, payload.get("creditsConsumed"));
    }

    @Test
    void compactedFinishedEvent_summaryUsesUncompressedOutputWhilePreviewStaysModelOutput() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("tool-call-compacted-daily")
                .name("getStockDaily")
                .arguments("{\"tsCode\":\"600519.SH\",\"startDateStr\":\"20260105\",\"endDateStr\":\"20260630\"}")
                .build();
        String raw = "{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{"
                + "\"ts_code\":\"600519.SH\",\"start_date\":\"20260105\",\"end_date\":\"20260630\","
                + "\"rows\":116}}";
        String compacted = "{\"ok\":true,\"tool\":\"getStockDaily\",\"data\":{"
                + "\"format\":\"tool_result truncated\",\"rawRef\":\"raw-ref:demo\","
                + "\"summary\":\"{\\\"ok\\\":true\",\"truncated\":true}}";
        when(toolRouter.invokeWithMeta(eq("getStockDaily"), anyMap())).thenReturn(
                ToolRouter.ToolInvocationResult.builder()
                        .output(compacted)
                        .observabilityOutput(raw)
                        .success(true).durationMs(50L).executed(true).build());

        ToolRouterToolExecutor.InvocationResult result = executor.executeWithResult(request, null);

        assertEquals(compacted, result.output());
        ArgumentCaptor<Map<String, Object>> finished = ArgumentCaptor.forClass(Map.class);
        verify(eventService).append(eq("run-123"), eq("user-456"), eq("TOOL_CALL_FINISHED"), finished.capture());
        Map<String, Object> payload = finished.getValue();
        assertEquals("股票历史日线", payload.get("tool_display_name"));
        assertEquals("获取 600519.SH 日线 116 条（20260105–20260630）", payload.get("display_summary"));
        assertEquals(compacted, payload.get("result_preview"));
    }
}
