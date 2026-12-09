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
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * queryDataset 在进程内 DuckDB 上的行为：挂载 CSV / JSON、行数截断、语句超时、
 * 关闭外部文件后拒绝读本机路径、同一用户同时只允许一条查询。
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
