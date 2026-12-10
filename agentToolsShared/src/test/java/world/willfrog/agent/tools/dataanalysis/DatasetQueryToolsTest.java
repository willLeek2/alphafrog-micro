package world.willfrog.agent.tools.dataanalysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.tools.support.ToolPromptTestFixture;
import world.willfrog.agent.tools.datafrog.PlatformObjectContentCache;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * queryDataset 在进程内 DuckDB 上的行为：挂载 CSV / JSON、行数截断、语句超时、
 * 关闭外部文件后拒绝读本机路径、同一用户同时只允许一条查询、
 * BACKGROUND 档行数上限、连接内存上限、进程内并发配额。
 */
class DatasetQueryToolsTest {

    private static final String RUN_ID = "run-dataset-query";
    private static final String USER_ID = "user-dataset-query";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private DatasetQueryTools tools;
    private AgentRunDatasetRegistry registry;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        tools = ToolPromptTestFixture.configure(new DatasetQueryTools(objectMapper));
        registry = mock(AgentRunDatasetRegistry.class);
        ReflectionTestUtils.setField(tools, "agentRunDatasetRegistry", registry);
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void mountsCsvAndReturnsTwoRows() throws Exception {
        Path csv = tempDir.resolve("t.csv");
        Files.writeString(csv, "id,value\n1,10\n2,20\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "d1", csv.toString(), "x", "t.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));

        JsonNode body = read(tools.queryDataset("SELECT * FROM t1", "1", "INTERACTIVE"));

        assertTrue(body.path("ok").asBoolean());
        assertEquals(2, body.path("row_count").asInt());
        assertEquals(2, body.path("rows").size());
        assertFalse(body.path("truncated").asBoolean());
    }

    @Test
    void interactiveTierTruncatesAfter100Rows() throws Exception {
        StringJoiner csv = new StringJoiner("\n");
        csv.add("id,value");
        for (int i = 1; i <= 120; i++) {
            csv.add(i + "," + (i * 10));
        }
        Path file = tempDir.resolve("wide.csv");
        Files.writeString(file, csv + "\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "d1", file.toString(), "x", "wide.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));

        JsonNode body = read(tools.queryDataset("SELECT * FROM t1", "1", "INTERACTIVE"));

        assertTrue(body.path("ok").asBoolean());
        assertTrue(body.path("truncated").asBoolean());
        assertEquals(100, body.path("row_count").asInt());
        assertEquals(100, body.path("row_cap").asInt());
        assertEquals(100, body.path("rows").size());
    }

    @Test
    void statementTimeoutReturnsNoPartialRows() throws Exception {
        Path csv = tempDir.resolve("t.csv");
        Files.writeString(csv, "id,value\n1,10\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "d1", csv.toString(), "x", "t.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));
        ReflectionTestUtils.setField(tools, "statementTimeoutOverrideSeconds", 1);

        long started = System.nanoTime();
        JsonNode body = read(tools.queryDataset(slowSql(), "1", "INTERACTIVE"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertFalse(body.path("ok").asBoolean(), body.toString());
        assertEquals("STATEMENT_TIMEOUT", body.path("error").path("code").asText());
        assertTrue(body.path("data").isEmpty() || !body.path("data").has("rows")
                || body.path("data").path("rows").isEmpty());
        assertTrue(elapsedMs < 15_000, "超时应在返回之前发生，实际 " + elapsedMs + " ms");
    }

    @Test
    void rejectsExternalFileAfterMount() throws Exception {
        Path csv = tempDir.resolve("t.csv");
        Files.writeString(csv, "id,value\n1,10\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "d1", csv.toString(), "x", "t.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));

        JsonNode body = read(tools.queryDataset(
                "SELECT * FROM read_csv_auto('/etc/hosts')", "1", "INTERACTIVE"));

        assertFalse(body.path("ok").asBoolean());
        assertEquals("SQL_FAILED", body.path("error").path("code").asText());
        String message = body.path("error").path("message").asText().toLowerCase();
        assertTrue(message.contains("permission")
                        || message.contains("external")
                        || message.contains("denied")
                        || message.contains("disabled")
                        || message.contains("access"),
                message);
    }

    @Test
    void sameUserSecondQueryIsRejectedWhileFirstIsRunning() throws Exception {
        Path csv = tempDir.resolve("t.csv");
        Files.writeString(csv, "id,value\n1,10\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "d1", csv.toString(), "x", "t.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));
        ReflectionTestUtils.setField(tools, "statementTimeoutOverrideSeconds", 30);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<String> firstResult = new AtomicReference<>();
        Future<?> first = pool.submit(() -> {
            AgentContext.setRunId(RUN_ID);
            AgentContext.setUserId(USER_ID);
            try {
                started.countDown();
                firstResult.set(tools.queryDataset(slowSql(), "1", "INTERACTIVE"));
            } finally {
                AgentContext.clear();
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        @SuppressWarnings("unchecked")
        Set<String> active = (Set<String>) ReflectionTestUtils.getField(tools, "activeUserQueries");
        long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (active != null && !active.contains(USER_ID) && System.nanoTime() < waitUntil) {
            Thread.sleep(10);
        }
        assertTrue(active != null && active.contains(USER_ID), "第一条查询应已占用会话");

        JsonNode second = read(tools.queryDataset("SELECT * FROM t1", "1", "INTERACTIVE"));
        assertFalse(second.path("ok").asBoolean(), second.toString());
        assertEquals("SESSION_QUERY_IN_PROGRESS", second.path("error").path("code").asText());

        first.get(60, TimeUnit.SECONDS);
        pool.shutdownNow();
    }

    @Test
    void concurrentQuotaRejectsSecondUserThenReleasesSlot() throws Exception {
        Path csv = tempDir.resolve("t.csv");
        Files.writeString(csv, "id,value\n1,10\n2,20\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "d1", csv.toString(), "x", "t.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));
        tools.configureMaxConcurrentQueries(1);
        ReflectionTestUtils.setField(tools, "statementTimeoutOverrideSeconds", 30);

        String userA = "user-slot-a";
        String userB = "user-slot-b";
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        Future<String> first = pool.submit(() -> {
            AgentContext.setRunId(RUN_ID);
            AgentContext.setUserId(userA);
            try {
                started.countDown();
                return tools.queryDataset(slowSql(), "1", "INTERACTIVE");
            } finally {
                AgentContext.clear();
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Semaphore slots = (Semaphore) ReflectionTestUtils.getField(tools, "querySlots");
        long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (slots != null && slots.availablePermits() != 0 && System.nanoTime() < waitUntil) {
            Thread.sleep(10);
        }
        assertTrue(slots != null && slots.availablePermits() == 0, "第一条查询应已占用并发配额");

        AgentContext.setUserId(userB);
        JsonNode second = read(tools.queryDataset("SELECT * FROM t1", "1", "INTERACTIVE"));
        assertFalse(second.path("ok").asBoolean(), second.toString());
        assertEquals("QUERY_SLOTS_BUSY", second.path("error").path("code").asText());

        first.get(60, TimeUnit.SECONDS);

        JsonNode retry = read(tools.queryDataset("SELECT * FROM t1", "1", "INTERACTIVE"));
        assertTrue(retry.path("ok").asBoolean(), retry.toString());
        assertEquals(2, retry.path("row_count").asInt());
        pool.shutdownNow();
    }

    @Test
    void backgroundTierTruncatesAfter1000Rows() throws Exception {
        StringJoiner csv = new StringJoiner("\n");
        csv.add("id,value");
        for (int i = 1; i <= 1200; i++) {
            csv.add(i + "," + (i * 10));
        }
        Path file = tempDir.resolve("background.csv");
        Files.writeString(file, csv + "\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(
                1, "d1", file.toString(), "x", "background.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));

        JsonNode body = read(tools.queryDataset("SELECT * FROM t1", "1", "BACKGROUND"));

        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertTrue(body.path("truncated").asBoolean());
        assertEquals(1000, body.path("row_count").asInt());
        assertEquals(1000, body.path("row_cap").asInt());
        assertEquals(1000, body.path("rows").size());
    }

    @Test
    void memoryLimitIsWrittenToEngineConnection() throws Exception {
        Path csv = tempDir.resolve("t.csv");
        Files.writeString(csv, "id,value\n1,10\n");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "d1", csv.toString(), "x", "t.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));
        ReflectionTestUtils.setField(tools, "memoryLimitMb", 128);

        JsonNode body = read(tools.queryDataset(
                "SELECT current_setting('memory_limit') AS memory_limit", "1", "INTERACTIVE"));

        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertEquals(1, body.path("row_count").asInt());
        String value = body.path("rows").get(0).get(0).asText().replace(" ", "").toLowerCase();
        // DuckDB 把连接属性 128MB 显示成 122.0 MiB（十进制 MB 换成二进制 MiB）。
        assertTrue(value.contains("122") || value.contains("128"),
                "连接属性 memory_limit=128MB 应写入引擎，实际 " + value);
    }

    @Test
    void jsonRootArrayBecomesRows() throws Exception {
        Path json = tempDir.resolve("data.json");
        Files.writeString(json, "[{\"a\":1},{\"a\":2}]");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, "j1", json.toString(), "x", "data.json");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));

        JsonNode body = read(tools.queryDataset("SELECT * FROM t1", "1", "INTERACTIVE"));

        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertEquals(2, body.path("row_count").asInt());
    }

    @Test
    void originalDatasetIdResolvesTheSameMountedTable() throws Exception {
        Path csv = tempDir.resolve("t.csv");
        Files.writeString(csv, "id,value\n1,10\n2,20\n");
        String originalId = "run-dataset-query-stock-000001.SZ-20260608-20260612-abcd1234";
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(1, originalId, csv.toString(), "000001.SZ", "t.csv");
        when(registry.snapshot(RUN_ID)).thenReturn(new AgentRunDatasetSnapshot(List.of(entry), List.of()));
        when(registry.listDatasetNumbers(RUN_ID)).thenReturn(List.of(1));

        JsonNode body = read(tools.queryDataset("SELECT * FROM t1", originalId, "INTERACTIVE"));

        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertEquals(2, body.path("row_count").asInt());
    }

    @Test
    void unmountedPlatformObjectWithoutChannelFailsClosed() throws Exception {
        when(registry.snapshot(RUN_ID)).thenReturn(AgentRunDatasetSnapshot.empty());
        when(registry.listDatasetNumbers(RUN_ID)).thenReturn(List.of());

        JsonNode body = read(tools.queryDataset("SELECT 1", "ds_unmounted_object", "INTERACTIVE"));

        assertFalse(body.path("ok").asBoolean(), body.toString());
        assertEquals("PLATFORM_OBJECT_UNAVAILABLE", body.path("error").path("code").asText());
    }

    @Test
    void uncachedPlatformObjectMissingFileReturnsMountUnavailableCode() throws Exception {
        Path csv = tempDir.resolve("platform_objects").resolve("ds_big")
                .resolve("uncached-aaaa").resolve("data.csv");
        Files.createDirectories(csv.getParent());
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_big", csv.toString(), "x", "data.csv");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));
        ReflectionTestUtils.setField(tools, "platformObjectContentCache",
                mock(PlatformObjectContentCache.class));

        JsonNode body = read(tools.queryDataset("SELECT 1", "1", "INTERACTIVE"));

        assertFalse(body.path("ok").asBoolean(), body.toString());
        assertEquals("PLATFORM_OBJECT_UNAVAILABLE", body.path("error").path("code").asText());
        assertEquals("超过上限的对象副本已被清理，需要重新挂载",
                body.path("error").path("message").asText());
    }

    @Test
    void missingIntegerNumberStillReturnsIllegalRunLevelIds() throws Exception {
        when(registry.snapshot(RUN_ID)).thenReturn(AgentRunDatasetSnapshot.empty());
        when(registry.findDatasetByNumber(RUN_ID, 99)).thenReturn(Optional.empty());
        when(registry.listDatasetNumbers(RUN_ID)).thenReturn(List.of());

        JsonNode body = read(tools.queryDataset("SELECT 1", "99", "INTERACTIVE"));

        assertFalse(body.path("ok").asBoolean(), body.toString());
        assertEquals("ILLEGAL_RUN_LEVEL_IDS", body.path("error").path("code").asText());
        assertEquals("no_dataset_with_this_run_level_number",
                body.path("error").path("details").path("illegal_dataset_refs").get(0).path("reason").asText());
    }

    @Test
    void jsonRecordsPathUnnestsObjectArray() throws Exception {
        Path json = tempDir.resolve("wrapped.json");
        Files.writeString(json, "{\"rows\":[{\"a\":1},{\"a\":2}]}");
        Files.writeString(tempDir.resolve("wrapped.meta.json"),
                "{\"format\":\"json\",\"recordsPath\":\"rows\"}");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forDataset(
                1, "j2", json.toString(), "x", "wrapped.json");
        when(registry.findDatasetByNumber(RUN_ID, 1)).thenReturn(Optional.of(entry));

        JsonNode body = read(tools.queryDataset("SELECT * FROM t1", "1", "INTERACTIVE"));

        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertEquals(2, body.path("row_count").asInt());
    }

    private JsonNode read(String json) throws Exception {
        return objectMapper.readTree(json);
    }

    /** CPU 向的慢查询：整数求和在本机太快，md5 扫描才能拖过 1 秒档位。 */
    private static String slowSql() {
        return "SELECT sum(hash(md5(i::VARCHAR))) FROM range(40000000) t(i)";
    }
}
