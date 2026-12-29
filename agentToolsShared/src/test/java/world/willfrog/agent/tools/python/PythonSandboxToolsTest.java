package world.willfrog.agent.tools.python;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import world.willfrog.agent.platform.service.PromptAuthorityTestingExtension;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisOperationIdentity;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisTerminalRecorder;
import world.willfrog.agent.platform.debug.DebugObservabilityService;
import world.willfrog.agent.platform.wait.WaitGroupMemberExecutionContext;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.tools.datafrog.PlatformObjectContentCache;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskResultRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskStatusRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 260623-harness-optimization-02: 锁定 PythonSandboxTools.executePython 的 02 行为。
 *
 * <p>覆盖范围：
 * <ul>
 *   <li>空 dataset_ids → MISSING_DATASET_IDS</li>
 *   <li>缺 runId / registry → RUN_LEVEL_IDS_UNAVAILABLE</li>
 *   <li>Q12 非法编号 → ILLEGAL_RUN_LEVEL_IDS + 列出 legal numbers</li>
 *   <li>Q13 选中子集 → pathsDatasetCsv 反映 sub-snapshot, pathManifestCsv 反映全 run</li>
 *   <li>protobuf 字段被注入到 ExecuteRequest（pathsDatasetCsv / pathManifestCsv）</li>
 *   <li>CSV 占位符 /__AF_INPUT__/ 在 CSV 内容中</li>
 * </ul>
 */
@ExtendWith(PromptAuthorityTestingExtension.class)
class PythonSandboxToolsTest {

    private PythonSandboxTools tools;
    private PythonSandboxService sandboxService;
    private AgentRunDatasetRegistry registry;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @BeforeEach
    void setUp() {
        tools = configure(new PythonSandboxTools(mapper));
        sandboxService = mock(PythonSandboxService.class);
        registry = mock(AgentRunDatasetRegistry.class);
        // executePython 是实例方法，registry 通过 setter 注入（业务路径是 Spring @Autowired(required=false)）
        tools.setAgentRunDatasetRegistry(registry);
        // 通过反射注入 dubbo proxy（@DubboReference 字段），避免启动失败
        try {
            java.lang.reflect.Field f = PythonSandboxTools.class.getDeclaredField("pythonSandboxService");
            f.setAccessible(true);
            f.set(tools, sandboxService);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        // 账本删除后框架自己生成 PREPARING 档位凭证；这里只挂成员存储、终态记录器与档位阈值配置。
        WaitGroupStore members = mock(WaitGroupStore.class);
        when(members.recordMemberPreparing(anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(
                tools, "waitGroupStore", members);
        org.springframework.test.util.ReflectionTestUtils.setField(
                tools, "dataAnalysisTerminalRecorder", mock(DataAnalysisTerminalRecorder.class));
        org.springframework.test.util.ReflectionTestUtils.setField(
                tools, "dataAnalysisCapacityProperties", new DataAnalysisCapacityProperties());
        AgentContext.setRunId("run-test");
        AgentContext.setToolCallId("legacy-fixture-call");
    }

    /** 真数据集：容量规划需要行数/字节/列这些公开元数据，缺了会在建任务前被拒绝。 */
    private AgentRunDatasetEntry datasetEntry(int number, String originalId, String fileName) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createDirectories(tempDir.resolve(originalId));
        java.nio.file.Path file = dir.resolve(fileName);
        java.nio.file.Files.writeString(file, "id\n1\n");
        String stem = fileName.substring(0, fileName.lastIndexOf('.'));
        java.nio.file.Files.writeString(dir.resolve(stem + ".meta.json"),
                "{\"rowCount\":1,\"bytes\":2,\"columns\":[\"id\"]}");
        return AgentRunDatasetEntry.forDataset(number, originalId, file.toString(), "000300.SH", fileName);
    }

    private AgentRunDatasetEntry manifestEntry(int number, String originalId, String fileName,
                                               java.util.List<String> related) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createDirectories(tempDir.resolve("mf-" + originalId));
        java.nio.file.Path file = dir.resolve(fileName);
        java.nio.file.Files.writeString(file, "{}");
        java.nio.file.Files.writeString(dir.resolve("meta.json"),
                "{\"rowCount\":1,\"bytes\":2,\"columns\":[\"id\"]}");
        return AgentRunDatasetEntry.forManifest(number, originalId, file.toString(), "UNCERTAIN", fileName, related);
    }

    /**
     * 第二版只有成员派发这一条路：成功路径不再返回结果，而是把后台任务交出去并抛挂起信号。
     * 这里装好成员上下文（身份与工具推导的一致），测试继续断言交给沙箱的请求内容。
     */
    private void executeAsMember(String code, String datasetIds, String manifestIds, Integer timeout) {
        DataAnalysisOperationIdentity identity =
                new DataAnalysisOperationIdentity("run-test", "legacy-fixture-call", 1);
        WaitGroupMemberExecutionContext.Snapshot member = new WaitGroupMemberExecutionContext.Snapshot(
                "run-test", 77L, "member-1", 0, "legacy-fixture-call", identity.operationId(), "segment");
        try (WaitGroupMemberExecutionContext.Scope ignored =
                     WaitGroupMemberExecutionContext.install(member)) {
            assertThrows(WaitGroupMemberPendingException.class,
                    () -> tools.executePython(code, datasetIds, manifestIds, null, timeout));
        }
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void emptyDatasetIdsShouldReturnMissingIds() throws Exception {
        String result = tools.executePython("print(1)", "", null, null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("MISSING_IDS", root.path("error").path("code").asText());
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void blankRunIdShouldReturnRunLevelIdsUnavailable() throws Exception {
        AgentContext.clear();
        String result = tools.executePython("print(1)", "1", null, null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("RUN_LEVEL_IDS_UNAVAILABLE", root.path("error").path("code").asText());
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void illegalDatasetNumberShouldReportLegalNumbers() throws Exception {
        // 只有 1 个 dataset(编号 1) + 1 个 manifest(编号 1)，但 caller 传了 2, 99, abc
        AgentRunDatasetEntry ds = AgentRunDatasetEntry.forDataset(
                1, "ds-a", "/p/ds-a", "000300.SH", "a.csv");
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 2)).thenReturn(Optional.empty());
        when(registry.findManifestByNumber("run-test", 2)).thenReturn(Optional.empty());
        when(registry.findDatasetByNumber("run-test", 99)).thenReturn(Optional.empty());
        when(registry.findManifestByNumber("run-test", 99)).thenReturn(Optional.empty());
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds),
                        List.of(AgentRunDatasetEntry.forManifest(
                                1, "m-x", "/p/m-x", "UNCERTAIN", "manifest.json", List.of("1")))));

        String result = tools.executePython("print(1)", "2,99,abc", null, null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("ILLEGAL_RUN_LEVEL_IDS", root.path("error").path("code").asText());
        JsonNode details = root.path("error").path("details");
        // dataset_ids "2,99,abc" → 3 个 illegal_dataset_refs (2/99/abc 都没匹配到)
        assertEquals(3, details.path("illegal_dataset_refs").size());
        assertEquals(1, details.path("legal_dataset_numbers").get(0).asInt());
        assertEquals(1, details.path("legal_manifest_numbers").get(0).asInt());
        // input "abc" 不是整数也不是已登记 originalId → no_dataset_with_this_original_id
        boolean sawOriginalMiss = false;
        for (JsonNode ref : details.path("illegal_dataset_refs")) {
            if ("abc".equals(ref.path("input").asText())) {
                assertEquals("no_dataset_with_this_original_id", ref.path("reason").asText());
                sawOriginalMiss = true;
            }
        }
        assertTrue(sawOriginalMiss, "abc 应当标记为 no_dataset_with_this_original_id");
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void validRunLevelNumbersShouldInjectCsvAndCallSandbox() throws Exception {
        AgentRunDatasetEntry ds = datasetEntry(1, "ds-a", "a.csv");
        AgentRunDatasetEntry mf = manifestEntry(1, "m-x", "manifest.json", List.of("1"));

        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(ds));
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(mf));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds), List.of(mf)));

        // 模拟 sandbox 任务一次成功
        ExecuteResponse createResp = ExecuteResponse.newBuilder()
                .setTaskId("task-1").build();
        when(sandboxService.createTask(any())).thenReturn(createResp);
        TaskStatusResponse doneStatus = TaskStatusResponse.newBuilder()
                .setStatus("SUCCEEDED").build();
        TaskResultResponse resultResp = TaskResultResponse.newBuilder()
                .setExitCode(0)
                .setStdout("hello")
                .setStderr("")
                .setDatasetDir("/sandbox/runs/task-1/input")
                .build();
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class))).thenReturn(doneStatus);
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(resultResp);

        // caller 传 dataset 编号 1 + manifest 编号 1（Q4 结论：两个独立空间都从 1 开始）
        executeAsMember("print('hi')", "1", "1", 5);

        // 抓 createTask 的入参验证 CSV 注入
        ArgumentCaptor<ExecuteRequest> captor = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandboxService, times(1)).createTask(captor.capture());
        ExecuteRequest sent = captor.getValue();

        // pathsDatasetCsv 反映 sub-snapshot (只 caller 选中的 dataset 1)
        String dsCsv = sent.getPathsDatasetCsv();
        assertTrue(dsCsv.contains("1,/__AF_INPUT__/_run_dataset_1/a.csv,000300.SH"),
                "pathsDatasetCsv 应含 dataset 1 行；got: " + dsCsv);
        assertTrue(dsCsv.contains("agent_run_dataset_id,dataset_file_path,from_ts_code"),
                "pathsDatasetCsv 表头应存在");

        // pathManifestCsv 反映 sub-snapshot (只 caller 选中的 manifest 1)
        // MF1 之后是 sub-snapshot 而非全 run snapshot；
        // MF2 + round 4 之后 related_dataset_ids 是 run-level number (1) 而非 originalId (ds-a)
        String mfCsv = sent.getPathManifestCsv();
        assertTrue(mfCsv.contains("m-x"),
                "pathManifestCsv 应含 m-x; got: " + mfCsv);
        assertTrue(mfCsv.contains("agent_run_manifest_id,manifest_file_path,related_dataset_ids"),
                "pathManifestCsv 表头应存在");
        boolean hasRunLevelNumber = mfCsv.contains("_run_manifest_1/manifest.json,1\n")
                || mfCsv.contains("_run_manifest_1/manifest.json,1,");
        assertTrue(hasRunLevelNumber,
                "pathManifestCsv related_dataset_ids 应该是 run-level number; got: " + mfCsv);

        // 协议里不再有 datasetId（单数）字段：首个 mount 的 originalId
        // 就是 datasetIds 列表首项。
        // datasetIds (list) 含 caller 显式选中的 ds-a + m-x (manifest 也会被 mount)
        // m-x 是 sandbox 内 cross-ref 用，走 pathManifestCsv
        assertEquals("ds-a", sent.getDatasetIdsList().get(0));
    }

    @Test
    void emptyResolvedIdsShouldReturnEmptyResolvedIds() throws Exception {
        // registry 里什么都没有，但 caller 也不传 → empty 路径
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of());
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of());
        when(registry.snapshot("run-test"))
                .thenReturn(world.willfrog.agent.workflow.AgentRunDatasetSnapshot.empty());
        String result = tools.executePython("print(1)", "1", null, null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("ILLEGAL_RUN_LEVEL_IDS", root.path("error").path("code").asText());
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void loadToolDescriptionShouldLoadFromClasspathResource() {
        // 资源路径 prompts/python/execute_python_tool_description.txt 已由 02 owner 维护（cleanup 阶段）
        String desc = PythonSandboxTools.loadToolDescription();
        assertNotNull(desc);
        assertFalse(desc.isBlank(), "loaded description should not be blank");
        assertTrue(desc.contains("Execute Python code in a secure sandbox"),
                "description should start with that line; got: " + desc);
        // 02 spec §5.2: 必须体现 agent run-level dataset_ids / manifest_ids 语义
        assertTrue(desc.contains("dataset_ids") && desc.contains("manifest_ids"),
                "description should mention both dataset_ids and manifest_ids; got: " + desc);
        assertTrue(desc.contains("agent run-level") || desc.contains("run-level"),
                "description should mention run-level numbering; got: " + desc);
        // sandbox 输入面明示（paths_dataset.csv / path_manifest.csv）
        assertTrue(desc.contains("paths_dataset.csv") && desc.contains("path_manifest.csv"),
                "description should mention both CSV input surfaces; got: " + desc);
    }

    @Test
    void manifestIdsOnlyShouldResolveManifestAndItsRelatedDatasets() throws Exception {
        // Option A: dataset_ids=null + manifest_ids="1" → manifest 1
        // 隐式带其 member dataset 1 (run-level number space, spec §A.4) 一同 mount + 写入 paths_dataset.csv
        AgentRunDatasetEntry ds1 = datasetEntry(1, "ds-a", "a.csv");
        AgentRunDatasetEntry mf1 = manifestEntry(1, "m-x", "manifest.json", List.of("1"));

        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(ds1));
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(mf1));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds1), List.of(mf1)));

        ExecuteResponse createResp = ExecuteResponse.newBuilder().setTaskId("task-m").build();
        when(sandboxService.createTask(any())).thenReturn(createResp);
        TaskStatusResponse doneStatus = TaskStatusResponse.newBuilder().setStatus("SUCCEEDED").build();
        TaskResultResponse resultResp = TaskResultResponse.newBuilder()
                .setExitCode(0).setStdout("ok").setStderr("")
                .setDatasetDir("/sandbox/runs/task-m/input").build();
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class))).thenReturn(doneStatus);
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(resultResp);

        // 只传 manifest_ids="1", 不传 dataset_ids
        executeAsMember("print('m')", null, "1", null);

        ArgumentCaptor<ExecuteRequest> captor = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandboxService, times(1)).createTask(captor.capture());
        ExecuteRequest sent = captor.getValue();
        String dsCsv = sent.getPathsDatasetCsv();
        assertTrue(dsCsv.contains("agent_run_dataset_id"),
                "pathsDatasetCsv 应有 header; got: " + dsCsv);
        // manifest-only 时，member dataset 仍须写入 pathsDatasetCsv 并 mount
        assertTrue(dsCsv.contains("ds-a"),
                "manifest-only 模式下 pathsDatasetCsv 应包含 member dataset; got: " + dsCsv);

        // pathManifestCsv 含 manifest 1
        String mfCsv = sent.getPathManifestCsv();
        assertTrue(mfCsv.contains("m-x"),
                "pathManifestCsv 应含 m-x; got: " + mfCsv);

        // 协议里不再有 datasetId（单数）字段：首个 mount 的 originalId
        //（仍是 manifest 的 m-x）就是 datasetIds 列表首项。
        // datasetIds 包含 manifest + 其 member datasets
        assertEquals("m-x", sent.getDatasetIdsList().get(0));
        assertTrue(sent.getDatasetIdsList().contains("ds-a"));
    }

    @Test
    void bothDatasetAndManifestIdsShouldBeIndependent() throws Exception {
        // MF1: dataset_ids="1" + manifest_ids="1" 都传 → 两个空间独立解析
        AgentRunDatasetEntry ds1 = datasetEntry(1, "ds-a", "a.csv");
        AgentRunDatasetEntry mf1 = manifestEntry(1, "m-x", "manifest.json", List.of("1"));

        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(ds1));
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(mf1));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds1), List.of(mf1)));

        ExecuteResponse createResp = ExecuteResponse.newBuilder().setTaskId("task-b").build();
        when(sandboxService.createTask(any())).thenReturn(createResp);
        TaskStatusResponse doneStatus = TaskStatusResponse.newBuilder().setStatus("SUCCEEDED").build();
        TaskResultResponse resultResp = TaskResultResponse.newBuilder()
                .setExitCode(0).setStdout("ok").setStderr("")
                .setDatasetDir("/sandbox/runs/task-b/input").build();
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class))).thenReturn(doneStatus);
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(resultResp);

        // dataset_ids="1" 和 manifest_ids="1" 都传
        executeAsMember("print('b')", "1", "1", null);

        ArgumentCaptor<ExecuteRequest> captor = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandboxService, times(1)).createTask(captor.capture());
        ExecuteRequest sent = captor.getValue();

        // pathsDatasetCsv 含 ds-a
        assertTrue(sent.getPathsDatasetCsv().contains("ds-a"));
        // pathManifestCsv 含 m-x
        assertTrue(sent.getPathManifestCsv().contains("m-x"));
    }

    @Test
    void illegalManifestNumberShouldReportSeparateFromDataset() throws Exception {
        // MF1: dataset_ids="1" 合法, manifest_ids="99" 非法 → 应报 ILLEGAL_RUN_LEVEL_IDS,
        //      illegal_manifest_refs 含 99, illegal_dataset_refs 为空
        AgentRunDatasetEntry ds1 = AgentRunDatasetEntry.forDataset(
                1, "ds-a", "/p/ds-a", "000300.SH", "a.csv");
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(ds1));
        when(registry.findManifestByNumber("run-test", 99)).thenReturn(Optional.empty());
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds1), List.of()));

        String result = tools.executePython("print(1)", "1", "99", null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("ILLEGAL_RUN_LEVEL_IDS", root.path("error").path("code").asText());
        JsonNode details = root.path("error").path("details");
        // dataset 1 合法 → illegal_dataset_refs 为空
        assertEquals(0, details.path("illegal_dataset_refs").size(),
                "dataset 1 应合法; got: " + details.path("illegal_dataset_refs"));
        // manifest 99 非法 → illegal_manifest_refs 含 1 项
        assertEquals(1, details.path("illegal_manifest_refs").size());
        assertEquals("99", details.path("illegal_manifest_refs").get(0).path("input").asText());
        verify(sandboxService, never()).createTask(any());
    }

    // ====== 260623-harness-optimization-02 Option A ======

    @Test
    void manifestOnlyWithMultipleMembersShouldMountAll() throws Exception {
        // manifest 1 包含 2 个 member datasets (run-level number 1 + 2)，
        // pathsDatasetCsv 应该有 2 个数据行，datasetIds 包含全部
        AgentRunDatasetEntry ds1 = datasetEntry(1, "ds-a", "a.csv");
        AgentRunDatasetEntry ds2 = datasetEntry(2, "ds-b", "b.csv");
        AgentRunDatasetEntry mf1 = manifestEntry(1, "m-x", "manifest.json", List.of("1", "2"));

        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1, 2));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(ds1));
        when(registry.findDatasetByNumber("run-test", 2)).thenReturn(Optional.of(ds2));
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(mf1));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds1, ds2), List.of(mf1)));

        ExecuteResponse createResp = ExecuteResponse.newBuilder().setTaskId("task-mm").build();
        when(sandboxService.createTask(any())).thenReturn(createResp);
        TaskStatusResponse doneStatus = TaskStatusResponse.newBuilder().setStatus("SUCCEEDED").build();
        TaskResultResponse resultResp = TaskResultResponse.newBuilder()
                .setExitCode(0).setStdout("ok").setStderr("")
                .setDatasetDir("/sandbox/runs/task-mm/input").build();
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class))).thenReturn(doneStatus);
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(resultResp);

        executeAsMember("print('m')", null, "1", null);

        ArgumentCaptor<ExecuteRequest> captor = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandboxService, times(1)).createTask(captor.capture());
        ExecuteRequest sent = captor.getValue();
        String dsCsv = sent.getPathsDatasetCsv();
        assertTrue(dsCsv.contains("ds-a") && dsCsv.contains("ds-b"),
                "pathsDatasetCsv 应含两个 member dataset; got: " + dsCsv);
        // datasetIds 包含 manifest + 两个 member datasets
        assertTrue(sent.getDatasetIdsList().contains("m-x"));
        assertTrue(sent.getDatasetIdsList().contains("ds-a"));
        assertTrue(sent.getDatasetIdsList().contains("ds-b"));
        // 协议里不再有 datasetId（单数）字段：primary（首个显式选中项，
        // 这里是 manifest 的 m-x）就是 datasetIds 列表首项。
        assertEquals("m-x", sent.getDatasetIdsList().get(0));
    }

    @Test
    void datasetAndManifestIdsWithMemberOverlapShouldNotDoubleMount() throws Exception {
        // dataset_ids="1" 显式选 ds1; manifest_ids="1" 显式选 mf1, mf1.related_dataset_ids 含 "1"
        // → ds1 不能在 mount 列表出现两次
        AgentRunDatasetEntry ds1 = datasetEntry(1, "ds-a", "a.csv");
        AgentRunDatasetEntry mf1 = manifestEntry(1, "m-x", "manifest.json", List.of("1"));

        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(ds1));
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(mf1));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds1), List.of(mf1)));

        ExecuteResponse createResp = ExecuteResponse.newBuilder().setTaskId("task-dedup").build();
        when(sandboxService.createTask(any())).thenReturn(createResp);
        TaskStatusResponse doneStatus = TaskStatusResponse.newBuilder().setStatus("SUCCEEDED").build();
        TaskResultResponse resultResp = TaskResultResponse.newBuilder()
                .setExitCode(0).setStdout("ok").setStderr("")
                .setDatasetDir("/sandbox/runs/task-dedup/input").build();
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class))).thenReturn(doneStatus);
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(resultResp);

        executeAsMember("print('d')", "1", "1", null);

        ArgumentCaptor<ExecuteRequest> captor = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandboxService, times(1)).createTask(captor.capture());
        ExecuteRequest sent = captor.getValue();
        // ds-a (explicit) + m-x (explicit) - 不能 duplicate
        List<String> ids = sent.getDatasetIdsList();
        long dsACount = ids.stream().filter("ds-a"::equals).count();
        long mXCount = ids.stream().filter("m-x"::equals).count();
        assertEquals(1, dsACount, "ds-a 应只出现一次 (显式选中，dedup 掉隐式 related); got: " + ids);
        assertEquals(1, mXCount, "m-x 应只出现一次; got: " + ids);
    }

    @Test
    void manifestWithNoResolvableRelatedNumberShouldFailBeforeSandboxDispatch() throws Exception {
        // mf1.related_dataset_ids 含 "99", 但 registry 里没有 number=99 的 dataset
        // → 当前 run 无可挂载成员，必须在 Java 侧 fail loud
        AgentRunDatasetEntry ds1 = AgentRunDatasetEntry.forDataset(
                1, "ds-a", "/p/ds-a", "000300.SH", "a.csv");
        AgentRunDatasetEntry mf1 = AgentRunDatasetEntry.forManifest(
                1, "m-x", "/p/m-x", "UNCERTAIN", "manifest.json", List.of("99"));

        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(ds1));
        when(registry.findDatasetByNumber("run-test", 99)).thenReturn(Optional.empty());
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(mf1));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds1), List.of(mf1)));

        String result = tools.executePython("print('s')", null, "1", null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("MANIFEST_MEMBERS_UNAVAILABLE", root.path("error").path("code").asText());
        assertEquals(1, root.path("error").path("details").path("manifest_numbers").get(0).asInt());
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void manifestWithEmptyRelatedIdsShouldFailBeforeSandboxDispatch() throws Exception {
        // mf1.related_dataset_ids 为空表示 run-level 绑定损坏，不能提交 header-only CSV
        AgentRunDatasetEntry mf1 = AgentRunDatasetEntry.forManifest(
                1, "m-x", "/p/m-x", "UNCERTAIN", "manifest.json", List.of());

        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of());
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(mf1));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(), List.of(mf1)));

        String result = tools.executePython("print('e')", null, "1", null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean());
        assertEquals("MANIFEST_MEMBERS_UNAVAILABLE", root.path("error").path("code").asText());
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void originalDatasetIdMountsWithoutLoadToolGuide() throws Exception {
        String originalId = "stock_daily-000001.SZ-20240101-20240105-abcd1234";
        AgentRunDatasetEntry ds = datasetEntry(1, originalId, "a.csv");
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of());
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(ds), List.of()));
        ExecuteResponse createResp = ExecuteResponse.newBuilder().setTaskId("task-oid").build();
        when(sandboxService.createTask(any())).thenReturn(createResp);
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class)))
                .thenReturn(TaskStatusResponse.newBuilder().setStatus("SUCCEEDED").build());
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class)))
                .thenReturn(TaskResultResponse.newBuilder()
                        .setExitCode(0).setStdout("ok").setStderr("")
                        .setDatasetDir("/sandbox/runs/task-oid/input").build());

        world.willfrog.agent.tools.docs.LoadToolGuideTool loadToolGuide =
                mock(world.willfrog.agent.tools.docs.LoadToolGuideTool.class);
        executeAsMember("print('oid')", originalId, null, null);

        ArgumentCaptor<ExecuteRequest> captor = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandboxService, times(1)).createTask(captor.capture());
        assertEquals(originalId, captor.getValue().getDatasetIdsList().get(0));
        verify(loadToolGuide, never()).loadToolGuide(anyString());
        verify(loadToolGuide, times(0)).loadToolGuide(anyString());
    }

    @Test
    void firstMountFailureReportsToolTotalWithResolutionCode() throws Exception {
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of());
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of());
        when(registry.snapshot("run-test")).thenReturn(AgentRunDatasetSnapshot.empty());
        DebugObservabilityService observability = enableObservability();

        String result = tools.executePython("print(1)", "ds_unwired_channel", null, null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean(), root.toString());
        assertEquals("PLATFORM_OBJECT_CHANNEL_UNAVAILABLE", root.path("error").path("code").asText());

        Map<String, Object> total = toolTotalPayload(observability);
        assertEquals("ERROR", total.get("status"));
        assertEquals("PLATFORM_OBJECT_CHANNEL_UNAVAILABLE", total.get("errorCategory"),
                "首次挂载失败应上报与错误信封一致的错误码");
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void uncachedPlatformObjectMissingFileReturnsRemountHintAtToolLayer() throws Exception {
        java.nio.file.Path uncachedCsv = tempDir.resolve("platform_objects").resolve("ds_big")
                .resolve("uncached-aaaa").resolve("data.csv");
        java.nio.file.Files.createDirectories(uncachedCsv.getParent());
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_big", uncachedCsv.toString(), "UNCERTAIN", "data.csv");
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of());
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(entry));
        when(registry.snapshot("run-test"))
                .thenReturn(new AgentRunDatasetSnapshot(List.of(entry), List.of()));
        org.springframework.test.util.ReflectionTestUtils.setField(
                tools, "platformObjectContentCache", mock(PlatformObjectContentCache.class));
        DebugObservabilityService observability = enableObservability();

        String result = tools.executePython("print(1)", "1", null, null, null);
        JsonNode root = mapper.readTree(result);
        assertFalse(root.path("ok").asBoolean(), root.toString());
        assertEquals("PLATFORM_OBJECT_UNAVAILABLE", root.path("error").path("code").asText());
        assertEquals("超过上限的对象副本已被清理，需要重新挂载",
                root.path("error").path("message").asText());
        assertEquals("ds_big", root.path("error").path("details").path("object_id").asText());
        assertFalse(root.path("error").path("details").has("registered_path"),
                "错误详情不应再携带本地路径: " + root.path("error"));

        Map<String, Object> total = toolTotalPayload(observability);
        assertEquals("ERROR", total.get("status"));
        assertEquals("PLATFORM_OBJECT_UNAVAILABLE", total.get("errorCategory"),
                "恢复失败应上报 restoreFailure.errorCode()");
        verify(sandboxService, never()).createTask(any());
    }

    @Test
    void afterMarketHistoryExportSameRunExecutePythonSeesPathManifestMembers() throws Exception {
        AgentRunDatasetEntry parquet = datasetEntry(1, "run-test-market_history_export-stock_list",
                "stock_list.parquet");
        AgentRunDatasetEntry manifest = manifestEntry(1, "manifest-market_history_export",
                "manifest.json", List.of("1"));
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of(1));
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(Optional.of(parquet));
        when(registry.findManifestByNumber("run-test", 1)).thenReturn(Optional.of(manifest));
        when(registry.snapshot("run-test"))
                .thenReturn(new world.willfrog.agent.workflow.AgentRunDatasetSnapshot(
                        List.of(parquet), List.of(manifest)));
        ExecuteResponse createResp = ExecuteResponse.newBuilder().setTaskId("task-export").build();
        when(sandboxService.createTask(any())).thenReturn(createResp);
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class)))
                .thenReturn(TaskStatusResponse.newBuilder().setStatus("SUCCEEDED").build());
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class)))
                .thenReturn(TaskResultResponse.newBuilder().setExitCode(0).setStdout("ok").setStderr("").build());

        executeAsMember("import pandas as pd\nprint(pd.read_csv('/sandbox/path_manifest.csv'))", null, "1", null);

        ArgumentCaptor<ExecuteRequest> captor = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandboxService, times(1)).createTask(captor.capture());
        ExecuteRequest sent = captor.getValue();
        String mfCsv = sent.getPathManifestCsv();
        assertTrue(mfCsv.contains("agent_run_manifest_id,manifest_file_path,related_dataset_ids"),
                "path_manifest.csv 应有表头; got: " + mfCsv);
        assertTrue(mfCsv.contains("manifest-market_history_export"),
                "清单行应能解析到导出清单; got: " + mfCsv);
        boolean relatedPointsToShard = mfCsv.contains("_run_manifest_1/manifest.json,1\n")
                || mfCsv.contains("_run_manifest_1/manifest.json,1,");
        assertTrue(relatedPointsToShard,
                "related_dataset_ids 应指向运行级分片编号 1; got: " + mfCsv);
        String dsCsv = sent.getPathsDatasetCsv();
        assertTrue(dsCsv.contains("stock_list.parquet"),
                "paths_dataset.csv 应含导出分片文件名; got: " + dsCsv);
    }

    private DebugObservabilityService enableObservability() {
        DebugObservabilityService observability = mock(DebugObservabilityService.class);
        when(observability.isEnabled()).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(
                tools, "debugObservabilityService", observability);
        return observability;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toolTotalPayload(DebugObservabilityService observability) {
        ArgumentCaptor<Map<String, Object>> payloads = ArgumentCaptor.forClass(Map.class);
        verify(observability, atLeastOnce()).emit(payloads.capture());
        return payloads.getAllValues().stream()
                .filter(payload -> "sandbox_tool_total".equals(payload.get("eventType")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有上报 sandbox_tool_total 指标"));
    }
}
