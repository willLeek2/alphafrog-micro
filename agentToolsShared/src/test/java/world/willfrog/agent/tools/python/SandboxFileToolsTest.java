package world.willfrog.agent.tools.python;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;
import world.willfrog.alphafrogmicro.sandbox.idl.AbortSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.AbortSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.DeleteSandboxFileReply;
import world.willfrog.alphafrogmicro.sandbox.idl.DeleteSandboxFileRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ListSandboxFilesReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ListSandboxFilesRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.ReadSandboxFileChunkReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ReadSandboxFileChunkRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ReplaceSandboxFileTextReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ReplaceSandboxFileTextRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileEntry;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileError;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileMatch;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxSkippedReasons;
import world.willfrog.alphafrogmicro.sandbox.idl.SearchSandboxFilesReply;
import world.willfrog.alphafrogmicro.sandbox.idl.SearchSandboxFilesRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceInfo;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceResult;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkReply;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 技能形态六项受控文件工具（SandboxFileTools）的单元测试：
 * 工作区获取失败与 WorkspaceResult 九个枚举值映射、归属/空值/状态校验先于归档恢复、
 * 三个归档依赖任一缺失时跳过并告警、只读根不取工作区不触发恢复、分块读取循环与续读、
 * 写入分块与放弃上传、失败信封 retryable 位于 error.details、技能读取事件与其余工具参数路由。
 */
class SandboxFileToolsTest {

    private static final String RUN_ID = "run-1";
    private static final String USER_ID = "user-1";
    private static final String GEN = "gen-" + "a".repeat(64);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(SandboxFileTools.class);
    private PythonSandboxService sandboxService;
    private SandboxFileTools tools;

    @BeforeEach
    void setUp() {
        sandboxService = mock(PythonSandboxService.class);
        tools = new SandboxFileTools(objectMapper);
        ReflectionTestUtils.setField(tools, "pythonSandboxService", sandboxService);
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        AgentContext.clear();
    }

    // ------------------------------------------------------------------
    // acquireWorkspace 失败与 WorkspaceResult 九个枚举值映射
    // ------------------------------------------------------------------

    @Test
    void acquireNullResponseAndExceptionReturnRetryableUnavailable() throws Exception {
        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(null);
        JsonNode nullReply = read(tools.listFiles("a", null, null, null, null, null));
        assertError(nullReply, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_ACQUIRE_UNAVAILABLE", true);
        assertTrue(nullReply.path("error").path("message").asText().contains("获取工作区暂时失败"));

        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class)))
                .thenThrow(new IllegalStateException("网关不可达"));
        JsonNode thrown = read(tools.listFiles("a", null, null, null, null, null));
        assertError(thrown, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_ACQUIRE_UNAVAILABLE", true);
        assertTrue(thrown.path("error").path("message").asText().contains("获取工作区暂时失败"));
    }

    @Test
    void acquireMissingRunIdOrAmbiguousResponseIsUnavailable() throws Exception {
        AgentContext.clear();
        JsonNode noRunId = read(tools.listFiles("a", null, null, null, null, null));
        assertError(noRunId, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_ACQUIRE_UNAVAILABLE", false);
        assertTrue(noRunId.path("error").path("message").asText().contains("缺少运行编号"));
        verify(sandboxService, never()).acquireWorkspace(any());

        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        // 同时带 workspace 与 workspaceResult 属于歧义响应：失败关闭
        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(
                AcquireWorkspaceResponse.newBuilder()
                        .setWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID))
                        .setWorkspaceResult(WorkspaceResult.WORKSPACE_DIRTY)
                        .build());
        JsonNode ambiguous = read(tools.listFiles("a", null, null, null, null, null));
        assertError(ambiguous, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_ACQUIRE_UNAVAILABLE", true);

        // 两个 presence 都缺省也属于失败
        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(
                AcquireWorkspaceResponse.newBuilder().build());
        JsonNode empty = read(tools.listFiles("a", null, null, null, null, null));
        assertError(empty, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_ACQUIRE_UNAVAILABLE", true);

        // error 文本非空同样失败
        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(
                AcquireWorkspaceResponse.newBuilder().setError("网关错误").build());
        JsonNode errored = read(tools.listFiles("a", null, null, null, null, null));
        assertError(errored, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_ACQUIRE_UNAVAILABLE", true);
    }

    @Test
    void workspaceResultNineEnumValuesMapToExpectedCodesAndMessages() throws Exception {
        Map<WorkspaceResult, String> expectedCodes = new LinkedHashMap<>();
        expectedCodes.put(WorkspaceResult.WORKSPACE_DIRTY, "WORKSPACE_DIRTY");
        expectedCodes.put(WorkspaceResult.WORKSPACE_NOT_FOUND, "WORKSPACE_NOT_FOUND");
        expectedCodes.put(WorkspaceResult.WORKSPACE_OWNERSHIP_MISMATCH, "WORKSPACE_OWNERSHIP_MISMATCH");
        expectedCodes.put(WorkspaceResult.WORKSPACE_DELETED, "WORKSPACE_DELETED");
        expectedCodes.put(WorkspaceResult.WORKSPACE_DELETING, "WORKSPACE_DELETING");
        expectedCodes.put(WorkspaceResult.WORKSPACE_IDENTITY_CONFLICT, "WORKSPACE_IDENTITY_CONFLICT");
        expectedCodes.put(WorkspaceResult.WORKSPACE_UNSUPPORTED, "WORKSPACE_UNSUPPORTED");
        expectedCodes.put(WorkspaceResult.WORKSPACE_RUN_INELIGIBLE, "WORKSPACE_RUN_INELIGIBLE");
        expectedCodes.put(WorkspaceResult.WORKSPACE_RESULT_UNSPECIFIED, "WORKSPACE_ACQUIRE_UNAVAILABLE");
        expectedCodes.put(WorkspaceResult.UNRECOGNIZED, "WORKSPACE_ACQUIRE_UNAVAILABLE");

        for (Map.Entry<WorkspaceResult, String> entry : expectedCodes.entrySet()) {
            WorkspaceResult result = entry.getKey();
            AcquireWorkspaceResponse.Builder builder = AcquireWorkspaceResponse.newBuilder();
            if (result == WorkspaceResult.UNRECOGNIZED) {
                builder.setWorkspaceResultValue(99);
            } else {
                builder.setWorkspaceResult(result);
            }
            AcquireWorkspaceResponse response = builder.build();
            when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(response);
            JsonNode body = read(tools.listFiles("a", null, null, null, null, null));
            assertError(body, SandboxFileTools.TOOL_LIST_FILES, entry.getValue(), false,
                    "WorkspaceResult " + result);
            assertFalse(body.path("error").path("message").asText().isBlank(),
                    "Result " + result + " 必须带中文消息");
            assertEquals(result.name(), body.path("error").path("details").path("original_result").asText(),
                    "Result " + result + " 必须保留原始枚举名与基线码");
        }
    }

    // ------------------------------------------------------------------
    // 归属 / 空值 / 状态校验先于归档恢复；三依赖与恢复调用
    // ------------------------------------------------------------------

    @Test
    void ownershipAndEmptyIdentityChecksFailBeforeArchiveRestore() throws Exception {
        WorkspaceArchiveRestorePort restorePort = mock(WorkspaceArchiveRestorePort.class);
        installRestoreDeps(restorePort, mock(AgentRunMapper.class), () -> new DeploymentIdentity("stable", GEN));

        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", "other-run"));
        JsonNode wrongOwner = read(tools.listFiles("a", null, null, null, null, null));
        assertError(wrongOwner, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_IDENTITY_CONFLICT", false);

        stubWorkspace(workspaceInfo(" ", "gen-1", "active", RUN_ID));
        JsonNode blankWorkspaceId = read(tools.listFiles("a", null, null, null, null, null));
        assertError(blankWorkspaceId, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_IDENTITY_CONFLICT", false);

        stubWorkspace(workspaceInfo("ws-1", " ", "active", RUN_ID));
        JsonNode blankGeneration = read(tools.listFiles("a", null, null, null, null, null));
        assertError(blankGeneration, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_IDENTITY_CONFLICT", false);

        verify(restorePort, never()).restoreIfNeeded(any(), anyString(), anyString());
    }

    @Test
    void nonActiveWorkspaceStatusFailsBeforeArchiveRestore() throws Exception {
        WorkspaceArchiveRestorePort restorePort = mock(WorkspaceArchiveRestorePort.class);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        installRestoreDeps(restorePort, runMapper, () -> new DeploymentIdentity("stable", GEN));

        stubWorkspace(workspaceInfo("ws-1", "gen-1", "dirty", RUN_ID));
        assertError(read(tools.listFiles("a", null, null, null, null, null)),
                SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_DIRTY", false);
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "deleting", RUN_ID));
        JsonNode deleting = read(tools.listFiles("a", null, null, null, null, null));
        assertError(deleting, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_DELETING", false);
        assertTrue(deleting.path("error").path("message").asText().contains("删除"));
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "deleted", RUN_ID));
        assertError(read(tools.listFiles("a", null, null, null, null, null)),
                SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_DELETED", false);
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "archived", RUN_ID));
        JsonNode unknown = read(tools.listFiles("a", null, null, null, null, null));
        assertError(unknown, SandboxFileTools.TOOL_LIST_FILES, "WORKSPACE_ACQUIRE_UNAVAILABLE", false);
        assertTrue(unknown.path("error").path("message").asText().contains("archived"));

        verify(restorePort, never()).restoreIfNeeded(any(), anyString(), anyString());
        verify(runMapper, never()).findByIdForDeployment(anyString(), anyString(), any());
    }

    @Test
    void workspaceActiveAndAllDependenciesPresentTriggersArchiveRestore() throws Exception {
        WorkspaceArchiveRestorePort restorePort = mock(WorkspaceArchiveRestorePort.class);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentRun currentRun = new AgentRun();
        currentRun.setId(RUN_ID);
        when(runMapper.findByIdForDeployment(RUN_ID, "stable", null)).thenReturn(currentRun);
        installRestoreDeps(restorePort, runMapper, () -> new DeploymentIdentity("stable", GEN, null));
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder().build());

        JsonNode body = read(tools.listFiles("a", null, null, null, null, null));

        assertTrue(body.path("ok").asBoolean());
        ArgumentCaptor<ListSandboxFilesRequest> requestCaptor =
                ArgumentCaptor.forClass(ListSandboxFilesRequest.class);
        verify(sandboxService).listSandboxFiles(requestCaptor.capture());
        assertEquals("ws-1", requestCaptor.getValue().getWorkspaceId());
        assertEquals("gen-1", requestCaptor.getValue().getWorkspaceGeneration());
        verify(runMapper).findByIdForDeployment(RUN_ID, "stable", null);
        verify(restorePort).restoreIfNeeded(currentRun, "ws-1", "gen-1");
    }

    @Test
    void anyMissingRestoreDependencySkipsRestoreAndLogsWarning() throws Exception {
        Object[][] cases = new Object[][] {
                {"WorkspaceArchiveRestorePort", null},
                {"AgentRunMapper", null},
                {"DeploymentIdentityProvider", null}
        };
        for (Object[] item : cases) {
            String missingName = (String) item[0];
            WorkspaceArchiveRestorePort restorePort = mock(WorkspaceArchiveRestorePort.class);
            AgentRunMapper runMapper = mock(AgentRunMapper.class);
            DeploymentIdentityProvider identityProvider = () -> new DeploymentIdentity("stable", GEN);
            installRestoreDeps(restorePort, runMapper, identityProvider);
            ReflectionTestUtils.setField(tools, switch (missingName) {
                case "WorkspaceArchiveRestorePort" -> "workspaceArchiveRestorePort";
                case "AgentRunMapper" -> "agentRunMapper";
                default -> "deploymentIdentityProvider";
            }, null);
            stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
            when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder().build());
            appender.list.clear();

            JsonNode body = read(tools.listFiles("a", null, null, null, null, null));

            assertTrue(body.path("ok").asBoolean(), missingName);
            verify(restorePort, never()).restoreIfNeeded(any(), anyString(), anyString());
            verify(runMapper, never()).findByIdForDeployment(anyString(), anyString(), any());
            assertTrue(appender.list.stream().anyMatch(event ->
                            event.getFormattedMessage().contains("文件工具跳过归档恢复")
                                    && event.getFormattedMessage().contains(missingName)
                                    && event.getFormattedMessage().contains(RUN_ID)),
                    "缺少依赖 " + missingName + " 时应告警并包含依赖名: " + appender.list);
        }
    }

    @Test
    void missingCurrentRunSkipsRestoreAndLogsWarning() throws Exception {
        WorkspaceArchiveRestorePort restorePort = mock(WorkspaceArchiveRestorePort.class);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        when(runMapper.findByIdForDeployment(RUN_ID, "stable", null)).thenReturn(null);
        installRestoreDeps(restorePort, runMapper, () -> new DeploymentIdentity("stable", GEN));
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder().build());
        appender.list.clear();

        JsonNode body = read(tools.listFiles("a", null, null, null, null, null));

        assertTrue(body.path("ok").asBoolean());
        verify(restorePort, never()).restoreIfNeeded(any(), anyString(), anyString());
        assertTrue(appender.list.stream().anyMatch(event ->
                event.getFormattedMessage().contains("文件工具跳过归档恢复，当前运行查不到")));
    }

    // ------------------------------------------------------------------
    // 只读根不取工作区、不触发恢复；工作区路径才取工作区
    // ------------------------------------------------------------------

    @Test
    void readOnlyRootsSkipAcquireAndRestoreAndPassRunIdWithoutWorkspaceIdentity() throws Exception {
        WorkspaceArchiveRestorePort restorePort = mock(WorkspaceArchiveRestorePort.class);
        installRestoreDeps(restorePort, mock(AgentRunMapper.class), () -> new DeploymentIdentity("stable", GEN));
        when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder().build());
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder().setText("内容").setLineCount(1)
                        .setTotalLines(1).setNextLine(2).setEof(true).build());
        when(sandboxService.searchSandboxFiles(any())).thenReturn(SearchSandboxFilesReply.newBuilder().build());

        tools.listFiles("/sandbox/skills", null, null, null, null, null);
        tools.readFile("/sandbox/input/demo/a.csv", null, null, null, null, null);
        tools.grepFiles("/sandbox/skills/demo", "x", null, null, null, null, null);

        verify(sandboxService, never()).acquireWorkspace(any());
        verify(restorePort, never()).restoreIfNeeded(any(), anyString(), anyString());

        ArgumentCaptor<ListSandboxFilesRequest> list = ArgumentCaptor.forClass(ListSandboxFilesRequest.class);
        verify(sandboxService).listSandboxFiles(list.capture());
        assertEquals(RUN_ID, list.getValue().getRunId());
        assertEquals("/sandbox/skills", list.getValue().getPath());
        assertEquals("", list.getValue().getWorkspaceId());
        assertFalse(list.getValue().hasWorkspaceGeneration());

        ArgumentCaptor<ReadSandboxFileChunkRequest> read = ArgumentCaptor.forClass(ReadSandboxFileChunkRequest.class);
        verify(sandboxService).readSandboxFileChunk(read.capture());
        assertEquals(RUN_ID, read.getValue().getRunId());
        assertEquals("/sandbox/input/demo/a.csv", read.getValue().getPath());
        assertEquals("", read.getValue().getWorkspaceId());
    }

    @Test
    void relativeWorkspacePathAcquiresWorkspaceAndCarriesIdentityAndLocationHints() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder().build());

        tools.listFiles("notes", "*.md", true, 5000, "workspace", "input_root_x");

        verify(sandboxService).acquireWorkspace(ArgumentCaptor.forClass(AcquireWorkspaceRequest.class).capture());
        ArgumentCaptor<ListSandboxFilesRequest> captor = ArgumentCaptor.forClass(ListSandboxFilesRequest.class);
        verify(sandboxService).listSandboxFiles(captor.capture());
        ListSandboxFilesRequest request = captor.getValue();
        assertEquals("/sandbox/workspace/notes", request.getPath());
        assertEquals(RUN_ID, request.getRunId());
        assertEquals("ws-1", request.getWorkspaceId());
        assertEquals("gen-1", request.getWorkspaceGeneration());
        assertEquals("workspace", request.getRoot());
        assertEquals("input_root_x", request.getInputRoot());
        assertEquals("*.md", request.getPattern());
        assertTrue(request.getRecursive());
        assertEquals(2000, request.getMaxEntries(), "max_entries 超上限应夹到 2000");
    }

    @Test
    void staticPathHelpersResolveDefaultsAndSkillNames() {
        assertEquals("/sandbox/workspace", SandboxFileTools.canonicalize(null, "/sandbox/workspace"));
        assertEquals("/sandbox/workspace/a/b", SandboxFileTools.canonicalize("././a/b", null));
        assertEquals("/sandbox/skills/x/y", SandboxFileTools.canonicalize("/sandbox/skills/x/y", null));
        assertNull(SandboxFileTools.canonicalize("  ", null));
        assertEquals("workspace", SandboxFileTools.categoryOf("/sandbox/workspace"));
        assertEquals("workspace", SandboxFileTools.categoryOf("/sandbox/workspace/a"));
        assertEquals("skills", SandboxFileTools.categoryOf("/sandbox/skills"));
        assertEquals("input", SandboxFileTools.categoryOf("/sandbox/input/a"));
        assertEquals("other", SandboxFileTools.categoryOf("/sandbox/other"));
        assertEquals("demo", SandboxFileTools.skillOf("/sandbox/skills/demo/guide.md"));
        assertEquals("demo", SandboxFileTools.skillOf("/sandbox/skills/demo"));
        assertNull(SandboxFileTools.skillOf("/sandbox/skills"));
        assertNull(SandboxFileTools.skillOf("/sandbox/workspace/demo/x"));
    }

    @Test
    void blankPathFailsWithInvalidArgumentForReadWriteEditDeleteAndListFiles() throws Exception {
        Map<String, String> outputs = new LinkedHashMap<>();
        outputs.put(SandboxFileTools.TOOL_READ_FILE, tools.readFile("  ", null, null, null, null, null));
        outputs.put(SandboxFileTools.TOOL_WRITE_FILE, tools.writeFile(null, "x", null, null));
        outputs.put(SandboxFileTools.TOOL_EDIT_FILE, tools.editFile("", "a", "b", null, null, null));
        outputs.put(SandboxFileTools.TOOL_DELETE_FILE, tools.deleteFile(" ", null, null));
        outputs.put(SandboxFileTools.TOOL_LIST_FILES + "-null", tools.listFiles(null, null, null, null, null, null));
        outputs.put(SandboxFileTools.TOOL_LIST_FILES + "-blank", tools.listFiles("  ", null, null, null, null, null));
        for (Map.Entry<String, String> entry : outputs.entrySet()) {
            JsonNode body = read(entry.getValue());
            String tool = entry.getKey().startsWith(SandboxFileTools.TOOL_LIST_FILES)
                    ? SandboxFileTools.TOOL_LIST_FILES : entry.getKey();
            assertEquals(tool, body.path("tool").asText(), tool);
            assertEquals("INVALID_ARGUMENT", body.path("error").path("code").asText(), tool);
            assertEquals("路径不能为空", body.path("error").path("message").asText(), tool);
            assertEquals("INVALID_ARGUMENT", body.path("error").path("category").asText(), tool);
        }
        verify(sandboxService, never()).acquireWorkspace(any());
        verify(sandboxService, never()).listSandboxFiles(any());
    }

    // ------------------------------------------------------------------
    // readFile 分块循环、续读、错误信封
    // ------------------------------------------------------------------

    @Test
    void readFileLoopsAcrossChunksUntilEofAndAdvancesCursor() throws Exception {
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder()
                        .setText("第一行\n").setLineCount(1).setTotalLines(3).setTotalBytes(20)
                        .setNextLine(2).setNextByteOffset(0).setEof(false).build(),
                ReadSandboxFileChunkReply.newBuilder()
                        .setText("第二行\n").setLineCount(1).setTotalLines(3).setTotalBytes(20)
                        .setNextLine(3).setNextByteOffset(0).setEof(true).build());

        JsonNode body = read(tools.readFile("/sandbox/input/r/a.txt", null, null, 200, null, null));

        assertTrue(body.path("ok").asBoolean());
        JsonNode data = body.path("data");
        assertEquals("第一行\n第二行\n", data.path("text").asText());
        assertEquals(1, data.path("offset").asInt());
        assertEquals(2, data.path("line_count").asInt());
        assertEquals(3, data.path("total_lines").asInt());
        assertEquals(3, data.path("next_offset").asInt());
        assertEquals(0, data.path("next_byte_offset").asInt());
        assertFalse(data.path("truncated").asBoolean());
        assertFalse(data.path("line_truncated").asBoolean());
        assertEquals(20, data.path("size_bytes").asLong());
        assertEquals(1, data.path("remaining_lines").asInt());

        ArgumentCaptor<ReadSandboxFileChunkRequest> captor =
                ArgumentCaptor.forClass(ReadSandboxFileChunkRequest.class);
        verify(sandboxService, times(2)).readSandboxFileChunk(captor.capture());
        List<ReadSandboxFileChunkRequest> requests = captor.getAllValues();
        assertEquals(1, requests.get(0).getStartLine());
        assertEquals(0, requests.get(0).getStartByteOffset());
        assertEquals(200, requests.get(0).getMaxLines());
        assertEquals(200_000, requests.get(0).getMaxBytes());
        assertEquals(2, requests.get(1).getStartLine());
        assertEquals(199, requests.get(1).getMaxLines());
        assertTrue(requests.get(1).getMaxBytes() <= 200_000);
    }

    @Test
    void readFileContinuationCarriesOffsetByteOffsetAndLimit() throws Exception {
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder()
                        .setText("续读").setLineCount(1).setTotalLines(5).setTotalBytes(99)
                        .setNextLine(3).setNextByteOffset(7).setEof(true).build());

        JsonNode body = read(tools.readFile("/sandbox/input/r/a.txt", 2, 4, 1, null, null));

        ArgumentCaptor<ReadSandboxFileChunkRequest> captor =
                ArgumentCaptor.forClass(ReadSandboxFileChunkRequest.class);
        verify(sandboxService).readSandboxFileChunk(captor.capture());
        assertEquals(2, captor.getValue().getStartLine());
        assertEquals(4, captor.getValue().getStartByteOffset());
        assertEquals(1, captor.getValue().getMaxLines());
        JsonNode data = body.path("data");
        assertEquals(2, data.path("offset").asInt());
        assertEquals(3, data.path("next_offset").asInt());
        assertEquals(7, data.path("next_byte_offset").asInt());
        assertEquals(3, data.path("remaining_lines").asInt());
        assertFalse(data.path("truncated").asBoolean());
    }

    @Test
    void readFileStopsOnLineTruncatedAndMarksTruncated() throws Exception {
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder()
                        .setText("截断的行").setLineCount(1).setTotalLines(2).setNextLine(1)
                        .setLineTruncated(true).setEof(false).build());

        JsonNode body = read(tools.readFile("/sandbox/input/r/a.txt", null, null, 10, null, null));

        assertTrue(body.path("data").path("line_truncated").asBoolean());
        assertTrue(body.path("data").path("truncated").asBoolean());
        verify(sandboxService, times(1)).readSandboxFileChunk(any());
    }

    @Test
    void readFileStopsWhenCharBudgetExhaustedOrNoProgress() throws Exception {
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder()
                        .setText("x".repeat(200_000)).setLineCount(1).setTotalLines(10)
                        .setNextLine(2).setEof(false).build());
        JsonNode budget = read(tools.readFile("/sandbox/input/r/a.txt", null, null, 10, null, null));
        assertTrue(budget.path("data").path("truncated").asBoolean());
        verify(sandboxService, times(1)).readSandboxFileChunk(any());

        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder()
                        .setText("").setLineCount(0).setTotalLines(10).setNextLine(1).setEof(false).build());
        JsonNode noProgress = read(tools.readFile("/sandbox/input/r/a.txt", null, null, 10, null, null));
        assertTrue(noProgress.path("data").path("truncated").asBoolean());
        verify(sandboxService, times(2)).readSandboxFileChunk(any());
    }

    @Test
    void readFileErrorReplyKeepsRetryableInsideDetails() throws Exception {
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder()
                        .setError(SandboxFileError.newBuilder()
                                .setCode("WORKSPACE_BUSY")
                                .setMessage("工作区正在执行沙箱任务或另一个写操作，请稍后重试")
                                .setRetryable(true))
                        .build());

        JsonNode body = read(tools.readFile("/sandbox/input/r/a.txt", null, null, null, null, null));

        assertError(body, SandboxFileTools.TOOL_READ_FILE, "WORKSPACE_BUSY", true);
        assertEquals("工作区正在执行沙箱任务或另一个写操作，请稍后重试",
                body.path("error").path("message").asText());
        assertEquals("RATE_LIMITED_OR_CAPACITY", body.path("error").path("category").asText());
        assertFalse(body.path("error").has("retryable"), "retryable 只能位于 error.details 内");
    }

    @Test
    void readFileNullReplyAndExceptionReturnRetryableUnavailable() throws Exception {
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(null);
        assertError(read(tools.readFile("/sandbox/input/r/a.txt", null, null, null, null, null)),
                SandboxFileTools.TOOL_READ_FILE, "SANDBOX_UNAVAILABLE", true);

        when(sandboxService.readSandboxFileChunk(any())).thenThrow(new IllegalStateException("超时"));
        assertError(read(tools.readFile("/sandbox/input/r/a.txt", null, null, null, null, null)),
                SandboxFileTools.TOOL_READ_FILE, "SANDBOX_UNAVAILABLE", true);
    }

    // ------------------------------------------------------------------
    // writeFile 分块上传与放弃上传
    // ------------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void writeFileSendsSingleChunkAndFinishesWithSha256() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-1").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenReturn(
                WriteSandboxFileChunkReply.newBuilder().setBytesWritten(6).build());
        when(sandboxService.finishSandboxFileWrite(any())).thenReturn(
                FinishSandboxFileWriteReply.newBuilder()
                        .setPath("/sandbox/workspace/a.txt").setSizeBytes(6).setCreated(true).build());

        JsonNode body = read(tools.writeFile("a.txt", "你好", null, null));

        assertTrue(body.path("ok").asBoolean());
        assertEquals("/sandbox/workspace/a.txt", body.path("data").path("path").asText());
        assertEquals(6, body.path("data").path("size_bytes").asLong());
        assertTrue(body.path("data").path("created").asBoolean());
        String expectedSha = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest("你好".getBytes(StandardCharsets.UTF_8)));

        ArgumentCaptor<BeginSandboxFileWriteRequest> begin =
                ArgumentCaptor.forClass(BeginSandboxFileWriteRequest.class);
        verify(sandboxService).beginSandboxFileWrite(begin.capture());
        assertEquals(RUN_ID, begin.getValue().getRunId());
        assertEquals("ws-1", begin.getValue().getWorkspaceId());
        assertEquals("gen-1", begin.getValue().getWorkspaceGeneration());
        assertEquals("/sandbox/workspace/a.txt", begin.getValue().getPath());
        assertEquals(6, begin.getValue().getTotalSize());
        assertEquals(expectedSha, begin.getValue().getExpectedSha256());

        ArgumentCaptor<WriteSandboxFileChunkRequest> chunk =
                ArgumentCaptor.forClass(WriteSandboxFileChunkRequest.class);
        verify(sandboxService).writeSandboxFileChunk(chunk.capture());
        assertEquals("up-1", chunk.getValue().getUploadId());
        assertEquals(0, chunk.getValue().getOffset());
        assertEquals("你好", chunk.getValue().getData().toStringUtf8());

        ArgumentCaptor<FinishSandboxFileWriteRequest> finish =
                ArgumentCaptor.forClass(FinishSandboxFileWriteRequest.class);
        verify(sandboxService).finishSandboxFileWrite(finish.capture());
        assertEquals("up-1", finish.getValue().getUploadId());
        assertEquals(expectedSha, finish.getValue().getSha256());
        verify(sandboxService, never()).abortSandboxFileWrite(any());
    }

    @Test
    void writeFileSplitsContentLargerThanOneMiBIntoChunks() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-big").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenReturn(
                WriteSandboxFileChunkReply.newBuilder().setBytesWritten(0).build());
        when(sandboxService.finishSandboxFileWrite(any())).thenReturn(
                FinishSandboxFileWriteReply.newBuilder().setPath("/sandbox/workspace/big.txt")
                        .setSizeBytes(1024 * 1024 + 5).setCreated(true).build());
        String content = "a".repeat(1024 * 1024 + 5);

        JsonNode body = read(tools.writeFile("big.txt", content, null, null));

        assertTrue(body.path("ok").asBoolean());
        ArgumentCaptor<WriteSandboxFileChunkRequest> chunk =
                ArgumentCaptor.forClass(WriteSandboxFileChunkRequest.class);
        verify(sandboxService, times(2)).writeSandboxFileChunk(chunk.capture());
        assertEquals(0, chunk.getAllValues().get(0).getOffset());
        assertEquals(1024 * 1024, chunk.getAllValues().get(0).getData().size());
        assertEquals(1024 * 1024, chunk.getAllValues().get(1).getOffset());
        assertEquals(5, chunk.getAllValues().get(1).getData().size());
    }

    @Test
    void writeFileChunkErrorAbortsUploadAndReturnsEnvelope() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-1").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenReturn(
                WriteSandboxFileChunkReply.newBuilder()
                        .setError(SandboxFileError.newBuilder()
                                .setCode("CHUNK_OUT_OF_ORDER").setMessage("分块顺序不对").setRetryable(false))
                        .build());
        when(sandboxService.abortSandboxFileWrite(any())).thenReturn(
                AbortSandboxFileWriteReply.newBuilder().build());

        JsonNode body = read(tools.writeFile("a.txt", "内容", null, null));

        assertError(body, SandboxFileTools.TOOL_WRITE_FILE, "CHUNK_OUT_OF_ORDER", false);
        ArgumentCaptor<AbortSandboxFileWriteRequest> abort =
                ArgumentCaptor.forClass(AbortSandboxFileWriteRequest.class);
        verify(sandboxService).abortSandboxFileWrite(abort.capture());
        assertEquals("up-1", abort.getValue().getUploadId());
        verify(sandboxService, never()).finishSandboxFileWrite(any());
    }

    @Test
    void writeFileExceptionDuringChunkAbortsUploadQuietly() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-1").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenThrow(new IllegalStateException("网络中断"));
        when(sandboxService.abortSandboxFileWrite(any())).thenReturn(
                AbortSandboxFileWriteReply.newBuilder().build());

        JsonNode body = read(tools.writeFile("a.txt", "内容", null, null));

        assertError(body, SandboxFileTools.TOOL_WRITE_FILE, "SANDBOX_UNAVAILABLE", true);
        verify(sandboxService).abortSandboxFileWrite(any());
    }

    @Test
    void writeFileBeginErrorDoesNotAbortAndBlankUploadIdIsUnavailable() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder()
                        .setError(SandboxFileError.newBuilder()
                                .setCode("FILE_TOO_LARGE").setMessage("文件大小超过 30 MiB 上限").setRetryable(false))
                        .build());
        JsonNode errorReply = read(tools.writeFile("a.txt", "x", null, null));
        assertError(errorReply, SandboxFileTools.TOOL_WRITE_FILE, "FILE_TOO_LARGE", false);
        verify(sandboxService, never()).abortSandboxFileWrite(any());

        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("  ").build());
        JsonNode blankUpload = read(tools.writeFile("a.txt", "x", null, null));
        assertError(blankUpload, SandboxFileTools.TOOL_WRITE_FILE, "SANDBOX_UNAVAILABLE", true);
    }

    @Test
    void writeFileEmptyOrNullContentWritesZeroChunks() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-empty").build());
        when(sandboxService.finishSandboxFileWrite(any())).thenReturn(
                FinishSandboxFileWriteReply.newBuilder().setPath("/sandbox/workspace/empty.txt")
                        .setSizeBytes(0).setCreated(true).build());

        JsonNode body = read(tools.writeFile("empty.txt", null, null, null));

        assertTrue(body.path("ok").asBoolean());
        verify(sandboxService, never()).writeSandboxFileChunk(any());
        ArgumentCaptor<BeginSandboxFileWriteRequest> begin =
                ArgumentCaptor.forClass(BeginSandboxFileWriteRequest.class);
        verify(sandboxService).beginSandboxFileWrite(begin.capture());
        assertEquals(0, begin.getValue().getTotalSize());
        String emptySha = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(new byte[0]));
        ArgumentCaptor<FinishSandboxFileWriteRequest> finish =
                ArgumentCaptor.forClass(FinishSandboxFileWriteRequest.class);
        verify(sandboxService).finishSandboxFileWrite(finish.capture());
        assertEquals(emptySha, finish.getValue().getSha256());
    }

    @Test
    void writeFileFinishErrorReturnsEnvelope() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-1").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenReturn(
                WriteSandboxFileChunkReply.newBuilder().setBytesWritten(1).build());
        when(sandboxService.finishSandboxFileWrite(any())).thenReturn(
                FinishSandboxFileWriteReply.newBuilder()
                        .setError(SandboxFileError.newBuilder()
                                .setCode("CHECKSUM_MISMATCH").setMessage("校验和不一致").setRetryable(false))
                        .build());

        JsonNode body = read(tools.writeFile("a.txt", "x", null, null));

        assertError(body, SandboxFileTools.TOOL_WRITE_FILE, "CHECKSUM_MISMATCH", false);
    }

    @Test
    void writeFileNullFinishReplyAbortsUploadAndReturnsUnavailable() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.beginSandboxFileWrite(any())).thenReturn(
                BeginSandboxFileWriteReply.newBuilder().setUploadId("up-null-finish").build());
        when(sandboxService.writeSandboxFileChunk(any())).thenReturn(
                WriteSandboxFileChunkReply.newBuilder().setBytesWritten(1).build());
        when(sandboxService.finishSandboxFileWrite(any())).thenReturn(null);
        when(sandboxService.abortSandboxFileWrite(any())).thenReturn(
                AbortSandboxFileWriteReply.newBuilder().build());

        JsonNode body = read(tools.writeFile("a.txt", "x", null, null));

        assertError(body, SandboxFileTools.TOOL_WRITE_FILE, "SANDBOX_UNAVAILABLE", true);
        ArgumentCaptor<AbortSandboxFileWriteRequest> abort =
                ArgumentCaptor.forClass(AbortSandboxFileWriteRequest.class);
        verify(sandboxService).abortSandboxFileWrite(abort.capture());
        assertEquals("up-null-finish", abort.getValue().getUploadId());
    }

    // ------------------------------------------------------------------
    // listFiles、editFile、deleteFile、grepFiles 参数与响应
    // ------------------------------------------------------------------

    @Test
    void listFilesReturnsEntriesAndTruncatedWithClampedDefaults() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder()
                .addEntries(SandboxFileEntry.newBuilder()
                        .setName("a.csv").setType("file").setSize(12).setMtime(100)
                        .setPath("/sandbox/workspace/a.csv"))
                .addEntries(SandboxFileEntry.newBuilder()
                        .setName("sub").setType("dir").setPath("/sandbox/workspace/sub"))
                .setTruncated(true)
                .build());

        JsonNode body = read(tools.listFiles("/sandbox/workspace", null, null, null, null, null));

        assertTrue(body.path("ok").asBoolean());
        JsonNode entries = body.path("data").path("entries");
        assertEquals(2, entries.size());
        assertEquals("a.csv", entries.get(0).path("name").asText());
        assertEquals("file", entries.get(0).path("type").asText());
        assertEquals(12, entries.get(0).path("size").asLong());
        assertEquals(100, entries.get(0).path("mtime").asLong());
        assertEquals("/sandbox/workspace/a.csv", entries.get(0).path("path").asText());
        assertEquals("dir", entries.get(1).path("type").asText());
        assertTrue(body.path("data").path("truncated").asBoolean());
        ArgumentCaptor<ListSandboxFilesRequest> captor = ArgumentCaptor.forClass(ListSandboxFilesRequest.class);
        verify(sandboxService).listSandboxFiles(captor.capture());
        assertEquals("/sandbox/workspace", captor.getValue().getPath());
        assertEquals(200, captor.getValue().getMaxEntries());
    }

    @Test
    void editFileSendsDefaultExpectedReplacementsAndReturnsCounts() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.replaceSandboxFileText(any())).thenReturn(
                ReplaceSandboxFileTextReply.newBuilder().setReplacements(2).setSizeBytes(10).build());

        JsonNode body = read(tools.editFile("a.txt", "旧", "新", null, null, null));

        assertTrue(body.path("ok").asBoolean());
        assertEquals(2, body.path("data").path("replacements").asInt());
        assertEquals(10, body.path("data").path("size_bytes").asLong());
        ArgumentCaptor<ReplaceSandboxFileTextRequest> captor =
                ArgumentCaptor.forClass(ReplaceSandboxFileTextRequest.class);
        verify(sandboxService).replaceSandboxFileText(captor.capture());
        assertEquals("/sandbox/workspace/a.txt", captor.getValue().getPath());
        assertEquals("旧", captor.getValue().getOldText());
        assertEquals("新", captor.getValue().getNewText());
        assertEquals(1, captor.getValue().getExpectedReplacements());
        assertEquals("ws-1", captor.getValue().getWorkspaceId());
    }

    @Test
    void deleteFileReturnsDeletedAndFallsBackToCanonicalPath() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.deleteSandboxFile(any())).thenReturn(
                DeleteSandboxFileReply.newBuilder().setDeleted(false).setPath("").build());

        JsonNode body = read(tools.deleteFile("gone.txt", null, null));

        assertTrue(body.path("ok").asBoolean());
        assertFalse(body.path("data").path("deleted").asBoolean());
        assertEquals("/sandbox/workspace/gone.txt", body.path("data").path("path").asText());
        ArgumentCaptor<DeleteSandboxFileRequest> captor =
                ArgumentCaptor.forClass(DeleteSandboxFileRequest.class);
        verify(sandboxService).deleteSandboxFile(captor.capture());
        assertEquals("/sandbox/workspace/gone.txt", captor.getValue().getPath());
    }

    @Test
    void grepFilesSendsOptionalCaseSensitiveAndReturnsMatchesAndSkippedReasons() throws Exception {
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.searchSandboxFiles(any())).thenReturn(SearchSandboxFilesReply.newBuilder()
                .addMatches(SandboxFileMatch.newBuilder()
                        .setPath("/sandbox/skills/demo/a.md").setLineNumber(3).setLineText("关键字"))
                .setMatchCount(1).setTruncated(false).setSkippedFiles(3)
                .setSkippedReasons(SandboxSkippedReasons.newBuilder()
                        .setBinary(1).setTooLarge(1).setSymlink(1).setSpecial(0))
                .build());

        JsonNode body = read(tools.grepFiles(null, "关键字", true, false, 9999, null, null));

        assertTrue(body.path("ok").asBoolean());
        JsonNode data = body.path("data");
        assertEquals(1, data.path("match_count").asInt());
        assertEquals(3, data.path("skipped_files").asInt());
        assertEquals(1, data.path("skipped_reasons").path("binary").asInt());
        assertEquals(1, data.path("skipped_reasons").path("too_large").asInt());
        assertEquals(1, data.path("skipped_reasons").path("symlink").asInt());
        assertEquals(0, data.path("skipped_reasons").path("special").asInt());
        JsonNode match = data.path("matches").get(0);
        assertEquals("/sandbox/skills/demo/a.md", match.path("path").asText());
        assertEquals(3, match.path("line_number").asInt());
        assertEquals("关键字", match.path("line_text").asText());

        ArgumentCaptor<SearchSandboxFilesRequest> captor =
                ArgumentCaptor.forClass(SearchSandboxFilesRequest.class);
        verify(sandboxService).searchSandboxFiles(captor.capture());
        SearchSandboxFilesRequest request = captor.getValue();
        assertEquals("/sandbox/workspace", request.getPath());
        assertEquals("关键字", request.getPattern());
        assertTrue(request.getRegex());
        assertTrue(request.hasCaseSensitive(), "显式传入 false 时也必须设置 optional 字段");
        assertFalse(request.getCaseSensitive());
        assertEquals(500, request.getMaxMatches(), "max_matches 超上限应夹到 500");
        assertEquals("ws-1", request.getWorkspaceId());
        verify(sandboxService).acquireWorkspace(any(AcquireWorkspaceRequest.class));
    }

    @Test
    void grepFilesOmitsCaseSensitiveWhenNotProvided() throws Exception {
        when(sandboxService.searchSandboxFiles(any())).thenReturn(SearchSandboxFilesReply.newBuilder().build());

        read(tools.grepFiles("/sandbox/input/r", "q", null, null, null, null, null));

        ArgumentCaptor<SearchSandboxFilesRequest> captor =
                ArgumentCaptor.forClass(SearchSandboxFilesRequest.class);
        verify(sandboxService).searchSandboxFiles(captor.capture());
        assertFalse(captor.getValue().hasCaseSensitive());
        assertEquals("/sandbox/input/r", captor.getValue().getPath());
    }

    // ------------------------------------------------------------------
    // 技能读取事件
    // ------------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void skillReadsAppendSkillDocumentReadEventsWithSkillPathAndTool() throws Exception {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ReflectionTestUtils.setField(tools, "agentRunEventService", eventService);
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder().setText("指南").setLineCount(1)
                        .setTotalLines(1).setNextLine(2).setEof(true).build());
        when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder()
                .addEntries(SandboxFileEntry.newBuilder()
                        .setName("b.md").setType("file").setPath("/sandbox/skills/other/b.md"))
                .build());
        when(sandboxService.searchSandboxFiles(any())).thenReturn(SearchSandboxFilesReply.newBuilder()
                .addMatches(SandboxFileMatch.newBuilder()
                        .setPath("/sandbox/skills/demo/c.md").setLineNumber(1).setLineText("x"))
                .build());

        tools.readFile("/sandbox/skills/demo/guide.md", null, null, null, null, null);
        tools.listFiles("/sandbox/skills", null, true, null, null, null);
        tools.grepFiles("/sandbox/skills/demo", "x", null, null, null, null, null);

        ArgumentCaptor<String> dedupeKeys = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object> payloads = ArgumentCaptor.forClass(Object.class);
        verify(eventService, times(3)).appendOnce(
                eq(RUN_ID), eq(USER_ID), eq("SKILL_DOCUMENT_READ"), dedupeKeys.capture(), payloads.capture());
        assertEquals(List.of(
                "skill-document-read:readFile:/sandbox/skills/demo/guide.md",
                "skill-document-read:listFiles:/sandbox/skills/other/b.md",
                "skill-document-read:grepFiles:/sandbox/skills/demo"), dedupeKeys.getAllValues());
        List<Map<String, Object>> payloadMaps = payloads.getAllValues().stream()
                .map(value -> (Map<String, Object>) value)
                .toList();
        assertEquals("demo", payloadMaps.get(0).get("skill"));
        assertEquals("/sandbox/skills/demo/guide.md", payloadMaps.get(0).get("path"));
        assertEquals("readFile", payloadMaps.get(0).get("tool"));
        assertEquals("other", payloadMaps.get(1).get("skill"));
        assertEquals("listFiles", payloadMaps.get(1).get("tool"));
        assertEquals("demo", payloadMaps.get(2).get("skill"));
        assertEquals("grepFiles", payloadMaps.get(2).get("tool"));
    }

    @Test
    void workspaceReadDoesNotAppendSkillEventAndEventFailureDoesNotBreakTool() throws Exception {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ReflectionTestUtils.setField(tools, "agentRunEventService", eventService);
        stubWorkspace(workspaceInfo("ws-1", "gen-1", "active", RUN_ID));
        when(sandboxService.readSandboxFileChunk(any())).thenReturn(
                ReadSandboxFileChunkReply.newBuilder().setText("指南").setLineCount(1)
                        .setTotalLines(1).setNextLine(2).setEof(true).build());

        tools.readFile("notes.md", null, null, null, null, null);
        verify(eventService, never()).appendOnce(any(), any(), any(), any(), any());

        when(eventService.appendOnce(any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("事件表暂时不可用"));
        JsonNode body = read(tools.readFile("/sandbox/skills/demo/guide.md", null, null, null, null, null));
        assertTrue(body.path("ok").asBoolean(), "事件追加失败不能影响工具结果");
    }

    @Test
    void skillEventRequiresRunAndUserContext() throws Exception {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ReflectionTestUtils.setField(tools, "agentRunEventService", eventService);
        AgentContext.clear();
        when(sandboxService.listSandboxFiles(any())).thenReturn(ListSandboxFilesReply.newBuilder()
                .addEntries(SandboxFileEntry.newBuilder()
                        .setName("b.md").setType("file").setPath("/sandbox/skills/demo/b.md"))
                .build());

        tools.listFiles("/sandbox/skills/demo", null, null, null, null, null);

        verify(eventService, never()).appendOnce(any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private void installRestoreDeps(WorkspaceArchiveRestorePort restorePort,
                                    AgentRunMapper runMapper,
                                    DeploymentIdentityProvider identityProvider) {
        ReflectionTestUtils.setField(tools, "workspaceArchiveRestorePort", restorePort);
        ReflectionTestUtils.setField(tools, "agentRunMapper", runMapper);
        ReflectionTestUtils.setField(tools, "deploymentIdentityProvider", identityProvider);
    }

    private void stubWorkspace(WorkspaceInfo workspace) {
        when(sandboxService.acquireWorkspace(any(AcquireWorkspaceRequest.class))).thenReturn(
                AcquireWorkspaceResponse.newBuilder().setWorkspace(workspace).build());
    }

    private static WorkspaceInfo workspaceInfo(String workspaceId, String generation,
                                               String status, String ownedByRunId) {
        return WorkspaceInfo.newBuilder()
                .setWorkspaceId(workspaceId)
                .setWorkspaceGeneration(generation)
                .setStatus(status)
                .setOwnedByRunId(ownedByRunId)
                .build();
    }

    private JsonNode read(String output) throws Exception {
        assertNotNull(output, "工具输出不能为空");
        return objectMapper.readTree(output);
    }

    private static void assertError(JsonNode body, String tool, String code, boolean retryable) {
        assertError(body, tool, code, retryable, "");
    }

    private static void assertError(JsonNode body, String tool, String code,
                                    boolean retryable, String message) {
        String prefix = message.isBlank() ? "" : (message + " ");
        assertFalse(body.path("ok").asBoolean(), prefix + "应返回失败信封: " + body);
        assertEquals(tool, body.path("tool").asText(), prefix + "tool 名");
        assertEquals(code, body.path("error").path("code").asText(), prefix + "错误码: " + body);
        assertEquals(retryable, body.path("error").path("details").path("retryable").asBoolean(),
                prefix + "retryable 位于 error.details: " + body);
        assertFalse(body.path("error").has("retryable"), prefix + "retryable 不得出现在 error 顶层");
        assertTrue(body.has("data"), prefix + "失败信封保留 data 字段");
    }
}
