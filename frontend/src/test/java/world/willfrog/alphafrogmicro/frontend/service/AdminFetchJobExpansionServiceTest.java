package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import world.willfrog.alphafrogmicro.common.fetchcatalog.FetchCatalogConfigLoader;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchJobExpansionService.LeafTask;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdminFetchJobExpansionServiceTest {

    private static AdminFetchJobExpansionService expansionService;

    @BeforeAll
    static void setUp() {
        FetchCatalogConfigLoader catalogLoader = new FetchCatalogConfigLoader();
        catalogLoader.load();
        AdminFetchConfig adminFetchConfig = mock(AdminFetchConfig.class);
        when(adminFetchConfig.current()).thenReturn(AdminFetchSettings.DEFAULT);
        expansionService = new AdminFetchJobExpansionService(
                catalogLoader, new FetchParamDefinitionService(catalogLoader), adminFetchConfig);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void rawIndexTasksWithExplicitCodesShouldSplitIntoNormalizedBatches(int taskSubType) {
        List<LeafTask> leaves = expansionService.expandJobBody(
                Map.of("tasks", List.of(rawIndexTask(taskSubType,
                        "000009.sh, 000010.SH,000009.SH,000011.SH"))), "tasks");

        assertEquals(2, leaves.size());
        assertEquals("000009.SH,000010.SH", leaves.get(0).taskParams.get("ts_codes"));
        assertEquals("000011.SH", leaves.get(1).taskParams.get("ts_codes"));
        assertEquals(2, leaves.get(0).taskParams.get("index_batch_limit"));
        assertFalse(leaves.get(0).taskParams.containsKey("index_count_limit"),
                "显式清单不应被本地指数总数限制截断");
        for (LeafTask leaf : leaves) {
            JSONObject payload = JSONObject.parseObject(leaf.dispatchPayload);
            assertEquals(leaf.taskParams.get("ts_codes"),
                    payload.getJSONObject("resolved_params").getString("ts_codes"));
        }
    }

    @Test
    void rawIndexTaskWithoutCodesShouldKeepSinglePositionalLeaf() {
        Map<String, Object> task = rawIndexTask(1, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) task.get("task_params");
        params.put("index_offset", 40);
        params.put("index_batch_limit", 20);

        List<LeafTask> leaves = expansionService.expandJobBody(Map.of("tasks", List.of(task)), "tasks");

        assertEquals(1, leaves.size());
        assertFalse(leaves.get(0).taskParams.containsKey("ts_codes"));
        assertEquals(40, leaves.get(0).taskParams.get("index_offset"));
        assertEquals(20, leaves.get(0).taskParams.get("index_batch_limit"));
    }

    @Test
    void tradeDateTaskSetWithExplicitCodesShouldExpandDatesTimesCodeBatches() {
        Map<String, Object> taskSet = indexTaskSet(1, "000009.SH,000010.SH,000011.SH");
        taskSet.put("trade_dates", Map.of("start_date", "20261218", "end_date", "20261219"));

        List<LeafTask> leaves = expansionService.expandJobBody(Map.of("task_sets", List.of(taskSet)), "task_sets");

        assertEquals(4, leaves.size());
        assertEquals("20261218", leaves.get(0).taskParams.get("trade_date"));
        assertEquals("20261218", leaves.get(1).taskParams.get("trade_date"));
        assertEquals("20261219", leaves.get(2).taskParams.get("trade_date"));
        assertEquals("20261219", leaves.get(3).taskParams.get("trade_date"));
        assertEquals("000009.SH,000010.SH", leaves.get(0).taskParams.get("ts_codes"));
        assertEquals("000011.SH", leaves.get(1).taskParams.get("ts_codes"));
        assertEquals("000009.SH,000010.SH", leaves.get(2).taskParams.get("ts_codes"));
        assertEquals("000011.SH", leaves.get(3).taskParams.get("ts_codes"));
    }

    @Test
    void indexBatchTaskSetWithExplicitCodesShouldSplitOnlyTheCodeList() {
        Map<String, Object> taskSet = indexTaskSet(2, "000009.SH,000010.SH,000011.SH");
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) taskSet.get("task_params");
        // 该既有目录变体没有声明 trade_date，但输出叶子需要它；这里沿用现有兼容输入，不修改目录旧行为。
        params.put("trade_date", "20261218");

        List<LeafTask> leaves = expansionService.expandJobBody(Map.of("task_sets", List.of(taskSet)), "task_sets");

        assertEquals(2, leaves.size());
        assertEquals("index_batches", leaves.get(0).taskSetMode);
        assertEquals("20261218", leaves.get(0).taskParams.get("trade_date"));
        assertEquals("000009.SH,000010.SH", leaves.get(0).taskParams.get("ts_codes"));
        assertEquals("000011.SH", leaves.get(1).taskParams.get("ts_codes"));
    }

    @Test
    void dateRangeTaskSetWithExplicitCodesShouldSplitTheCodeList() {
        Map<String, Object> taskSet = indexTaskSet(3, "000009.SH,000010.SH,000011.SH");
        taskSet.put("date_range", Map.of("start_date", "20261201", "end_date", "20261218"));

        List<LeafTask> leaves = expansionService.expandJobBody(Map.of("task_sets", List.of(taskSet)), "task_sets");

        assertEquals(2, leaves.size());
        assertEquals(3, leaves.get(0).taskSubType);
        assertEquals("20261201", leaves.get(0).taskParams.get("start_date"));
        assertEquals("20261218", leaves.get(0).taskParams.get("end_date"));
        assertEquals("000009.SH,000010.SH", leaves.get(0).taskParams.get("ts_codes"));
        assertEquals("000011.SH", leaves.get(1).taskParams.get("ts_codes"));
    }

    @Test
    void taskSetWithoutCodesShouldKeepOriginalPositionBatches() {
        Map<String, Object> taskSet = indexTaskSet(1, null);
        taskSet.put("trade_dates", Map.of("start_date", "20261218", "end_date", "20261218"));
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) taskSet.get("task_params");
        params.put("index_offset", 10);
        params.put("index_count_limit", 3);

        List<LeafTask> leaves = expansionService.expandJobBody(Map.of("task_sets", List.of(taskSet)), "task_sets");

        assertEquals(2, leaves.size());
        assertEquals(10, leaves.get(0).taskParams.get("index_offset"));
        assertEquals(12, leaves.get(1).taskParams.get("index_offset"));
        assertFalse(leaves.get(0).taskParams.containsKey("ts_codes"));
        assertFalse(leaves.get(1).taskParams.containsKey("ts_codes"));
    }

    @Test
    void explicitCodesShouldRejectBlankElementsInRawTasksAndTaskSets() {
        IllegalArgumentException rawError = assertThrows(IllegalArgumentException.class,
                () -> expansionService.expandJobBody(Map.of("tasks", List.of(
                        rawIndexTask(1, "000009.SH,,000010.SH"))), "tasks"));
        assertTrue(rawError.getMessage().contains("空白指数代码"));

        Map<String, Object> taskSet = indexTaskSet(1, "000009.SH, ,000010.SH");
        taskSet.put("trade_dates", Map.of("start_date", "20261218", "end_date", "20261218"));
        IllegalArgumentException setError = assertThrows(IllegalArgumentException.class,
                () -> expansionService.expandJobBody(Map.of("task_sets", List.of(taskSet)), "task_sets"));
        assertTrue(setError.getMessage().contains("空白指数代码"));
    }

    @Test
    void rawIndexTaskWithExplicitCodesAndNoBatchLimitShouldUseCatalogDefault5000() {
        Map<String, Object> task = rawIndexTask(1, "000009.sh, 000010.SH,000011.SH");
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) task.get("task_params");
        params.remove("index_batch_limit");

        List<LeafTask> leaves = expansionService.expandJobBody(Map.of("tasks", List.of(task)), "tasks");

        assertEquals(1, leaves.size());
        assertEquals("000009.SH,000010.SH,000011.SH", leaves.get(0).taskParams.get("ts_codes"));
        assertEquals(5000, leaves.get(0).taskParams.get("index_batch_limit"));
        assertFalse(leaves.get(0).taskParams.containsKey("index_count_limit"));
        JSONObject payload = JSONObject.parseObject(leaves.get(0).dispatchPayload);
        assertEquals("000009.SH,000010.SH,000011.SH",
                payload.getJSONObject("resolved_params").getString("ts_codes"));
    }

    private static Map<String, Object> rawIndexTask(int taskSubType, String tsCodes) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("index_batch_limit", 2);
        params.put("index_offset", 99);
        params.put("index_count_limit", 1);
        if (tsCodes != null) {
            params.put("ts_codes", tsCodes);
        }
        if (taskSubType == 1) {
            params.put("trade_date", "20261218");
        } else {
            params.put("start_date", "20261201");
            params.put("end_date", "20261218");
        }
        return Map.of("task_name", "index_quote", "task_sub_type", taskSubType, "task_params", params);
    }

    private static Map<String, Object> indexTaskSet(int taskSetSubType, String tsCodes) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("index_batch_limit", 2);
        params.put("index_offset", 99);
        params.put("index_count_limit", 1);
        if (tsCodes != null) {
            params.put("ts_codes", tsCodes);
        }
        Map<String, Object> taskSet = new LinkedHashMap<>();
        taskSet.put("task_name", "index_quote");
        taskSet.put("task_set_sub_type", taskSetSubType);
        taskSet.put("task_params", params);
        return taskSet;
    }
}
