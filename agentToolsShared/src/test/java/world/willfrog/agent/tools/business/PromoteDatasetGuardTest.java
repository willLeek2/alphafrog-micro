package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.datafrog.DataFrogObjectClient;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.datafrog.idl.RegisterDataObjectRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 统一入口写入能力 promote_dataset 的独立守卫：只读回测禁用、上下文缺失、配额与成功透传。 */
class PromoteDatasetGuardTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void readOnlyBacktestRunIsForbiddenBeforeQuotaOrOriginalTool() {
        for (Object flag : List.of(true, "true")) {
            BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
            h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                    extWithContext(Map.of("readOnlyBacktest", flag)));
            JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");
            BusinessDataEntryTestSupport.assertError(body, "READ_ONLY_SCENARIO_FORBIDDEN");
            assertEquals("纯只读回测场景不允许把结果转存为平台数据集",
                    body.path("error").path("message").asText());
            assertFalse(body.path("error").path("details").path("retryable").asBoolean(true));
            verify(h.promoteDatasetTool, never())
                    .promoteDatasetToPlatform(anyString(), anyString(), anyString());
            verify(h.budgetStore, never())
                    .tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
        }
    }

    @Test
    void portfolioRuleBacktestScenarioIsForbidden() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                extWithContext(Map.of("scenario", "portfolio_rule_backtest")));
        JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");
        BusinessDataEntryTestSupport.assertError(body, "READ_ONLY_SCENARIO_FORBIDDEN");
        verify(h.promoteDatasetTool, never())
                .promoteDatasetToPlatform(anyString(), anyString(), anyString());
    }

    @Test
    void benignReadOnlyKeysDoNotBlockPromote() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                extWithContext(Map.of("readonly", true, "read_only", true, "scenario", "normal")));
        when(h.promoteDatasetTool.promoteDatasetToPlatform("1", "测试对象", "统一入口测试"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("promoteDatasetToPlatform",
                        promoteResultData()));
        JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        verify(h.promoteDatasetTool)
                .promoteDatasetToPlatform("1", "测试对象", "统一入口测试");
    }

    @Test
    void roleDeniedPromoteFailsWithPermissionDeniedBeforeGuardAndQuota() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.roleExt("info_collection"));
        JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_PERMISSION_DENIED");
        verify(h.promoteDatasetTool, never())
                .promoteDatasetToPlatform(anyString(), anyString(), anyString());
        verify(h.budgetStore, never())
                .tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void missingRunOrUserContextReturnsWritePermissionDenied() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        AgentContext.setUserId("");
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, "", BusinessDataEntryTestSupport.skillExt(
                BusinessDataEntryTestSupport.defaultBudgets(), List.of()));
        JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");
        BusinessDataEntryTestSupport.assertError(body, "WRITE_PERMISSION_DENIED");
        assertEquals("缺少运行或用户上下文，无法写入平台数据集",
                body.path("error").path("message").asText());
        verify(h.promoteDatasetTool, never())
                .promoteDatasetToPlatform(anyString(), anyString(), anyString());
        verify(h.budgetStore, never())
                .tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void promoteQuotaExceededDoesNotCallOriginalTool() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.budgetStore.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);
        JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_CALL_BUDGET_EXCEEDED");
        assertEquals("promoteDatasetToPlatform",
                body.path("error").path("details").path("original_tool").asText());
        verify(h.promoteDatasetTool, never())
                .promoteDatasetToPlatform(anyString(), anyString(), anyString());
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
    }

    @Test
    void promoteSuccessKeepsOriginalDataInJsonFile() throws Exception {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        Map<String, Object> result = promoteResultData();
        when(h.promoteDatasetTool.promoteDatasetToPlatform("1", "测试对象", "统一入口测试"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("promoteDatasetToPlatform", result));

        JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertEquals("json", body.path("data").path("format").asText());
        ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
        verify(h.sandboxFileTools).writeWorkspaceFileBytes(
                org.mockito.ArgumentMatchers.eq("queryBusinessData"),
                org.mockito.ArgumentMatchers.eq("promote.json"), bytes.capture());
        JsonNode fileContent = BusinessDataEntryTestSupport.parse(
                new String(bytes.getValue(), StandardCharsets.UTF_8));
        assertEquals(8, fileContent.size());
        assertEquals(3, fileContent.path("dataset_number").asInt());
        assertEquals("ds-1", fileContent.path("dataset_id").asText());
        assertEquals("po-1", fileContent.path("platform_object_id").asText());
        assertTrue(body.path("data").path("preview_text").asText().contains("dataset_number"));
    }

    @Test
    void workspaceFilenameIsRejectedByRealToolAndWritesNoFile() {
        PromoteDatasetTool realTool = new PromoteDatasetTool(BusinessDataEntryTestSupport.MAPPER);
        AgentRunDatasetRegistry registry = mock(AgentRunDatasetRegistry.class);
        DataFrogObjectClient client = mock(DataFrogObjectClient.class);
        ReflectionTestUtils.setField(realTool, "agentRunDatasetRegistry", registry);
        ReflectionTestUtils.setField(realTool, "dataFrogObjectClient", client);
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness(realTool);
        h.stubSingleSkillRun();

        Map<String, Object> params = promoteParams();
        params.put("dataset_id", "result.csv");
        JsonNode body = h.execute("promote_dataset", params, "promote.json");

        BusinessDataEntryTestSupport.assertError(body, "INVALID_DATASET_ID");
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
        verify(client, never()).listMyDataObjects(anyString());
        verify(client, never()).registerDataObject(any(RegisterDataObjectRequest.class));
    }

    @Test
    void guardRejectionNeverCallsDataFrogObjectClient() {
        PromoteDatasetTool realTool = new PromoteDatasetTool(BusinessDataEntryTestSupport.MAPPER);
        AgentRunDatasetRegistry registry = mock(AgentRunDatasetRegistry.class);
        DataFrogObjectClient client = mock(DataFrogObjectClient.class);
        ReflectionTestUtils.setField(realTool, "agentRunDatasetRegistry", registry);
        ReflectionTestUtils.setField(realTool, "dataFrogObjectClient", client);
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness(realTool);
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                extWithContext(Map.of("readOnlyBacktest", true)));

        JsonNode body = h.execute("promote_dataset", promoteParams(), "promote.json");

        BusinessDataEntryTestSupport.assertError(body, "READ_ONLY_SCENARIO_FORBIDDEN");
        verify(client, never()).listMyDataObjects(anyString());
        verify(client, never()).registerDataObject(any(RegisterDataObjectRequest.class));
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
    }

    private static Map<String, Object> promoteResultData() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dataset_id", "ds-1");
        result.put("dataset_number", 3);
        result.put("name", "测试对象");
        result.put("description", "统一入口测试");
        result.put("platform_object_id", "po-1");
        result.put("status", "created");
        result.put("reused", false);
        result.put("platform_object", Map.of("id", "po-1"));
        return result;
    }

    private static Map<String, Object> promoteParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("dataset_id", "1");
        params.put("name", "测试对象");
        params.put("description", "统一入口测试");
        return params;
    }

    @SuppressWarnings("unchecked")
    private static String extWithContext(Map<String, Object> context) {
        Map<String, Object> ext;
        try {
            ext = BusinessDataEntryTestSupport.MAPPER.readValue(
                    BusinessDataEntryTestSupport.skillExt(
                            BusinessDataEntryTestSupport.defaultBudgets(), List.of()),
                    LinkedHashMap.class);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        ext.put("context_json", context);
        return BusinessDataEntryTestSupport.write(ext);
    }
}
