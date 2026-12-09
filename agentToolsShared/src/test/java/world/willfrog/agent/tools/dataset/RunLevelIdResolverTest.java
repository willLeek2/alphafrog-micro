package world.willfrog.agent.tools.dataset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.DatasetPersistedEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunLevelIdResolverTest {

    private AgentRunDatasetRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new AgentRunDatasetRegistry();
        registry.onDatasetPersisted(new DatasetPersistedEvent(
                this, "run-1", "stock_daily-000001.SZ-20240101-20240105-abcd1234",
                "/data/database_fetched/ds-a/a.csv", "000001.SZ", "a.csv"));
        registry.onDatasetPersisted(new DatasetPersistedEvent(
                this, "run-1", "ds_mounted",
                "/data/database_fetched/platform/ds_mounted/data.csv", "UNCERTAIN", "data.csv",
                DatasetPersistedEvent.SOURCE_PLATFORM_OBJECT));
    }

    @Test
    void parseIds_splitsCommaAndJsonArray() {
        assertEquals(List.of("1", "3"), List.of(RunLevelIdResolver.parseIds("1,3")));
        assertEquals(List.of("1", "2"), List.of(RunLevelIdResolver.parseIds("[1, \"2\"]")));
        assertEquals(0, RunLevelIdResolver.parseIds("").length);
        assertEquals(0, RunLevelIdResolver.parseIds(null).length);
    }

    @Test
    void resolveRunLevelNumbers_integerHit() {
        List<AgentRunDatasetEntry> resolved = new ArrayList<>();
        List<Map<String, Object>> illegal = new ArrayList<>();
        RunLevelIdResolver.resolveRunLevelNumbers(
                new String[]{"1"}, registry, "run-1", "dataset", resolved, illegal, false);
        assertEquals(1, resolved.size());
        assertEquals("stock_daily-000001.SZ-20240101-20240105-abcd1234", resolved.get(0).originalId());
        assertTrue(illegal.isEmpty());
    }

    @Test
    void resolveRunLevelNumbers_integerMissing() {
        List<AgentRunDatasetEntry> resolved = new ArrayList<>();
        List<Map<String, Object>> illegal = new ArrayList<>();
        RunLevelIdResolver.resolveRunLevelNumbers(
                new String[]{"99"}, registry, "run-1", "dataset", resolved, illegal, false);
        assertTrue(resolved.isEmpty());
        assertEquals(1, illegal.size());
        assertEquals("99", illegal.get(0).get("input"));
        assertEquals("no_dataset_with_this_run_level_number", illegal.get(0).get("reason"));
    }

    @Test
    void resolveRunLevelNumbers_nonIntegerStillNotAnInteger() {
        List<AgentRunDatasetEntry> resolved = new ArrayList<>();
        List<Map<String, Object>> illegal = new ArrayList<>();
        RunLevelIdResolver.resolveRunLevelNumbers(
                new String[]{"abc", "ds_x"}, registry, "run-1", "dataset", resolved, illegal, false);
        assertTrue(resolved.isEmpty());
        assertEquals(2, illegal.size());
        assertEquals("not_an_integer", illegal.get(0).get("reason"));
        assertEquals("abc", illegal.get(0).get("input"));
        assertEquals("not_an_integer", illegal.get(1).get("reason"));
        assertEquals("ds_x", illegal.get(1).get("input"));
    }

    @Test
    void resolveFlexibleIds_originalDatasetIdHit() {
        RunLevelIdResolver.FlexibleIdResolution result = RunLevelIdResolver.resolveFlexibleIds(
                new String[]{"stock_daily-000001.SZ-20240101-20240105-abcd1234"},
                registry, "run-1", "dataset", false);
        assertEquals(1, result.resolved().size());
        assertEquals(1, result.resolved().get(0).number());
        assertTrue(result.illegal().isEmpty());
        assertTrue(result.unmountedPlatformObjectIds().isEmpty());
    }

    @Test
    void resolveFlexibleIds_originalDatasetIdMissing() {
        RunLevelIdResolver.FlexibleIdResolution result = RunLevelIdResolver.resolveFlexibleIds(
                new String[]{"unknown-original-id"}, registry, "run-1", "dataset", false);
        assertTrue(result.resolved().isEmpty());
        assertEquals(1, result.illegal().size());
        assertEquals("no_dataset_with_this_original_id", result.illegal().get(0).get("reason"));
        assertTrue(result.unmountedPlatformObjectIds().isEmpty());
    }

    @Test
    void resolveFlexibleIds_dsPrefixAlreadyMounted() {
        RunLevelIdResolver.FlexibleIdResolution result = RunLevelIdResolver.resolveFlexibleIds(
                new String[]{"ds_mounted"}, registry, "run-1", "dataset", false);
        assertEquals(1, result.resolved().size());
        assertEquals("ds_mounted", result.resolved().get(0).originalId());
        assertTrue(result.unmountedPlatformObjectIds().isEmpty());
        assertTrue(result.illegal().isEmpty());
    }

    @Test
    void resolveFlexibleIds_dsPrefixNotMounted() {
        RunLevelIdResolver.FlexibleIdResolution result = RunLevelIdResolver.resolveFlexibleIds(
                new String[]{"ds_new_object"}, registry, "run-1", "dataset", false);
        assertTrue(result.resolved().isEmpty());
        assertTrue(result.illegal().isEmpty());
        assertEquals(List.of("ds_new_object"), result.unmountedPlatformObjectIds());
    }

    @Test
    void resolveFlexibleIds_mixedIntegerOriginalAndUnmountedDs() {
        RunLevelIdResolver.FlexibleIdResolution result = RunLevelIdResolver.resolveFlexibleIds(
                new String[]{"1", "stock_daily-000001.SZ-20240101-20240105-abcd1234", "ds_pending"},
                registry, "run-1", "dataset", false);
        assertEquals(2, result.resolved().size());
        assertEquals(1, result.resolved().get(0).number());
        assertEquals(1, result.resolved().get(1).number());
        assertTrue(result.illegal().isEmpty());
        assertEquals(List.of("ds_pending"), result.unmountedPlatformObjectIds());
    }
}
