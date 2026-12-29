package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.router.ToolResultCacheService;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileError;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceInfo;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceResult;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkReply;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 统一入口写工作区文件字节（SandboxFileTools.writeWorkspaceFileBytes）与
 * 六个文件工具写阶段未写入错误在 ToolRouter 中的未执行/防重语义回归。
 */
class SandboxFileToolsWriteFailureQuotaTest {

    private static final String RUN_ID = "run-file-1";
    private static final String USER_ID = "user-file-1";

    private PythonSandboxService sandboxService;
    private SandboxFileTools tools;

    @BeforeEach
    void setUp() {
        AgentContext.clear();
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        AgentContext.setToolCallId("call-file-1");
        sandboxService = mock(PythonSandboxService.class);
        tools = new SandboxFileTools(BusinessDataEntryTestSupport.MAPPER);
        ReflectionTestUtils.setField(tools, "pythonSandboxService", sandboxService);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    // ------------------------------------------------------------------
    // writeWorkspaceFileBytes 宿主机写字节
    // ------------------------------------------------------------------

    @Test
    void writeWorkspaceFileBytesAlwaysWritesWorkspacePathWithEnvelope() throws Exception {
        stubWorkspace();
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-1").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenReturn(
                WriteSandboxFileChunkReply.newBuilder().setBytesWritten(10).build());
        when(sandboxService.finishSandboxFileWrite(any())).thenReturn(
                FinishSandboxFileWriteReply.newBuilder()
                        .setPath("/sandbox/workspace/out.csv").setSizeBytes(10).setCreated(true).build());

        byte[] payload = "a,b\r\n1,2\r\n".getBytes(StandardCharsets.UTF_8);
        JsonNode body = BusinessDataEntryTestSupport.parse(
                tools.writeWorkspaceFileBytes("queryBusinessData", "out.csv", payload));

        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertEquals("queryBusinessData", body.path("tool").asText());
        assertEquals("/sandbox/workspace/out.csv", body.path("data").path("path").asText());
        assertEquals(payload.length, body.path("data").path("size_bytes").asInt());
        assertTrue(body.path("data").path("created").asBoolean());

        ArgumentCaptor<BeginSandboxFileWriteRequest> begin =
                ArgumentCaptor.forClass(BeginSandboxFileWriteRequest.class);
        verify(sandboxService).beginSandboxFileWrite(begin.capture());
        assertEquals("/sandbox/workspace/out.csv", begin.getValue().getPath());
        assertEquals(payload.length, begin.getValue().getTotalSize());
        String expectedSha = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(payload));
        assertEquals(expectedSha, begin.getValue().getExpectedSha256());

        ArgumentCaptor<FinishSandboxFileWriteRequest> finish =
                ArgumentCaptor.forClass(FinishSandboxFileWriteRequest.class);
        verify(sandboxService).finishSandboxFileWrite(finish.capture());
        assertEquals("up-1", finish.getValue().getUploadId());
        assertEquals(expectedSha, finish.getValue().getSha256());
    }

    @Test
    void writeWorkspaceFileBytesBeginBusyReturnsRetryableErrorAndSkipsChunks() throws Exception {
        stubWorkspace();
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder()
                        .setError(SandboxFileError.newBuilder()
                                .setCode("WORKSPACE_BUSY")
                                .setMessage("工作区正在执行沙箱任务或另一个写操作，请稍后重试")
                                .setRetryable(true))
                        .build());

        JsonNode body = BusinessDataEntryTestSupport.parse(
                tools.writeWorkspaceFileBytes("queryBusinessData", "out.csv",
                        "x".getBytes(StandardCharsets.UTF_8)));

        assertFalse(body.path("ok").asBoolean());
        assertEquals("queryBusinessData", body.path("tool").asText());
        assertEquals("WORKSPACE_BUSY", body.path("error").path("code").asText());
        assertTrue(body.path("error").path("details").path("retryable").asBoolean());
        verify(sandboxService, never()).writeSandboxFileChunk(any());
        verify(sandboxService, never()).finishSandboxFileWrite(any());
    }

    @Test
    void writeWorkspaceFileBytesFinishReleaseFailedKeepsEnvelopeCode() throws Exception {
        stubWorkspace();
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-1").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenReturn(
                WriteSandboxFileChunkReply.newBuilder().setBytesWritten(1).build());
        when(sandboxService.finishSandboxFileWrite(any())).thenReturn(
                FinishSandboxFileWriteReply.newBuilder()
                        .setError(SandboxFileError.newBuilder()
                                .setCode("FINISH_RELEASE_FAILED")
                                .setMessage("文件已写入，但释放工作区占用失败，请稍后核对文件内容")
                                .setRetryable(true))
                        .build());

        JsonNode body = BusinessDataEntryTestSupport.parse(
                tools.writeWorkspaceFileBytes("queryBusinessData", "out.csv",
                        "x".getBytes(StandardCharsets.UTF_8)));

        assertFalse(body.path("ok").asBoolean());
        assertEquals("FINISH_RELEASE_FAILED", body.path("error").path("code").asText());
        assertTrue(body.path("error").path("message").asText().contains("文件已写入"));
    }

    @Test
    void writeWorkspaceFileBytesAcquireStateFailurePropagatesWorkspaceCode() throws Exception {
        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(
                AcquireWorkspaceResponse.newBuilder()
                        .setWorkspaceResult(WorkspaceResult.WORKSPACE_DIRTY)
                        .build());

        JsonNode body = BusinessDataEntryTestSupport.parse(
                tools.writeWorkspaceFileBytes("queryBusinessData", "out.csv",
                        "x".getBytes(StandardCharsets.UTF_8)));

        assertFalse(body.path("ok").asBoolean());
        assertEquals("queryBusinessData", body.path("tool").asText());
        assertEquals("WORKSPACE_DIRTY", body.path("error").path("code").asText());
        verify(sandboxService, never()).beginSandboxFileWrite(any());
    }

    @Test
    void writeWorkspaceFileBytesEmptyFileNameReturnsInvalidArgument() throws Exception {
        JsonNode body = BusinessDataEntryTestSupport.parse(
                tools.writeWorkspaceFileBytes("queryBusinessData", "  ", new byte[0]));
        assertFalse(body.path("ok").asBoolean());
        assertEquals("INVALID_ARGUMENT", body.path("error").path("code").asText());
        verify(sandboxService, never()).acquireWorkspace(any());
    }

    // ------------------------------------------------------------------
    // 六个文件工具写阶段失败：未执行 / 已执行
    // ------------------------------------------------------------------

    @Test
    void fileToolWriteStageNotWrittenFailuresCountAsUnexecutedAndReleaseQuota() throws Exception {
        List<String> codes = List.of("WORKSPACE_BUSY", "WORKSPACE_TOO_LARGE",
                "WORKSPACE_TOO_MANY_ENTRIES", "WORKSPACE_ACQUIRE_UNAVAILABLE", "FILE_TOO_LARGE");
        for (String toolName : List.of("writeFile", "editFile", "deleteFile")) {
            for (String code : codes) {
                ToolRouter.ToolInvocationResult result = invokeFileTool(toolName, code);
                assertFalse(result.isExecuted(), toolName + "/" + code + " 应判定为未执行");
                assertFalse(result.isSuccess());
                JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
                assertEquals(code, body.path("error").path("code").asText());
            }
        }
    }

    @Test
    void fileToolFinishReleaseFailedAndSuccessCountAsExecuted() throws Exception {
        for (String toolName : List.of("writeFile", "editFile", "deleteFile")) {
            ToolRouter.ToolInvocationResult releaseFailed = invokeFileTool(toolName, "FINISH_RELEASE_FAILED");
            assertTrue(releaseFailed.isExecuted(), toolName + " FINISH_RELEASE_FAILED 应视为已执行");
        }
    }

    @Test
    void fileToolSuccessPathCountsAsExecutedAndDoesNotReleaseQuota() throws Exception {
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        AgentContext.setToolCallId("call-file-ok");
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        SandboxFileTools sandbox = mock(SandboxFileTools.class);
        when(sandbox.writeFile(anyString(), anyString(), any(), any())).thenReturn(
                BusinessDataEntryTestSupport.okEnvelope("writeFile",
                        Map.of("path", "/sandbox/workspace/a.txt", "size_bytes", 1, "created", true)));
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setExt(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("writeFile"), Map.of("writeFile", 2), 50));
        when(mapper.findById(RUN_ID)).thenReturn(run);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "sandboxFileTools", sandbox);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("writeFile",
                Map.of("path", "a.txt", "content", "x"));

        assertTrue(result.isExecuted());
        assertTrue(result.isSuccess());
        verify(store, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private ToolRouter.ToolInvocationResult invokeFileTool(String toolName, String errorCode) {
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        AgentContext.setToolCallId("call-file-1");
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        SandboxFileTools sandbox = mock(SandboxFileTools.class);
        String envelope = BusinessDataEntryTestSupport.errorEnvelope(
                toolName, errorCode, "写文件失败", Map.of("retryable", true));
        when(sandbox.writeFile(anyString(), anyString(), any(), any())).thenReturn(envelope);
        when(sandbox.editFile(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(envelope);
        when(sandbox.deleteFile(anyString(), any(), any())).thenReturn(envelope);
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), eq(toolName), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setExt(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("writeFile", "editFile", "deleteFile"),
                Map.of("writeFile", 2, "editFile", 2, "deleteFile", 2), 50));
        when(mapper.findById(RUN_ID)).thenReturn(run);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "sandboxFileTools", sandbox);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", "a.txt");
        if ("writeFile".equals(toolName)) {
            args.put("content", "x");
        } else if ("editFile".equals(toolName)) {
            args.put("old_text", "a");
            args.put("new_text", "b");
            args.put("expected_replacements", 1);
        }
        ToolRouter.ToolInvocationResult result = router.invokeWithMeta(toolName, args);
        boolean shouldRelease = !"FINISH_RELEASE_FAILED".equals(errorCode);
        if (shouldRelease) {
            verify(store, times(1)).release(RUN_ID, 1, toolName,
                    "per-tool:" + RUN_ID + ":1:" + toolName + ":call-file-1");
        } else {
            verify(store, never()).release(anyString(), anyInt(), anyString(), anyString());
        }
        return result;
    }

    private void stubWorkspace() {
        WorkspaceInfo workspace = WorkspaceInfo.newBuilder()
                .setWorkspaceId("ws-1")
                .setWorkspaceGeneration("gen-1")
                .setStatus("active")
                .setOwnedByRunId(RUN_ID)
                .build();
        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(
                AcquireWorkspaceResponse.newBuilder().setWorkspace(workspace).build());
    }
}
