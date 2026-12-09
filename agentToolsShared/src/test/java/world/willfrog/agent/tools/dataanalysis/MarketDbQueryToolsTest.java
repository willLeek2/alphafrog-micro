package world.willfrog.agent.tools.dataanalysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.tools.support.ToolPromptTestFixture;
import world.willfrog.alphafrogmicro.common.datasource.MarketDbQuerySourceSelector;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * queryMarketDb 的管理员开关、连接装配与只读 SQL 执行。
 *
 * <p>CTE / 子查询 / 行数截断走内嵌 DuckDB：执行器会发 PostgreSQL 的
 * {@code SET LOCAL statement_timeout}，测试连接把这条语句吞掉，其余语句仍由 DuckDB 执行。</p>
 */
class MarketDbQueryToolsTest {

    private static final String RUN_ID = "run-market-db";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private MarketDbQueryTools tools;
    private AgentRunMapper agentRunMapper;

    @BeforeEach
    void setUp() {
        tools = ToolPromptTestFixture.configure(new MarketDbQueryTools(objectMapper));
        agentRunMapper = mock(AgentRunMapper.class);
        ReflectionTestUtils.setField(tools, "agentRunMapper", agentRunMapper);
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId("user-market-db");
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void nonAdminRunIsRejected() throws Exception {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setExt("{\"is_admin\":false}");
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run);

        JsonNode body = read(tools.queryMarketDb("SELECT 1", "INTERACTIVE"));

        assertFalse(body.path("ok").asBoolean());
        assertEquals("NOT_ADMIN", body.path("error").path("code").asText());
    }

    @Test
    void missingSelectorIsUnavailable() throws Exception {
        installAdminRun();

        JsonNode body = read(tools.queryMarketDb("SELECT 1", "INTERACTIVE"));

        assertFalse(body.path("ok").asBoolean());
        assertEquals("MARKET_DB_UNAVAILABLE", body.path("error").path("code").asText());
    }

    @Test
    void cteAndSubqueryRunOnEmbeddedDuckDb() throws Exception {
        installAdminRun();
        ReflectionTestUtils.setField(tools, "marketDbQuerySourceSelector",
                new MarketDbQuerySourceSelector(embeddedDuckDb(), null, false));

        JsonNode cte = read(tools.queryMarketDb(
                "WITH x AS (SELECT 1 AS n) SELECT * FROM x", "INTERACTIVE"));
        assertTrue(cte.path("ok").asBoolean(), cte.toString());
        assertEquals(1, cte.path("row_count").asInt());
        assertEquals(1, cte.path("rows").get(0).get(0).asInt());

        JsonNode subquery = read(tools.queryMarketDb(
                "SELECT * FROM (SELECT 1 AS n) t", "INTERACTIVE"));
        assertTrue(subquery.path("ok").asBoolean(), subquery.toString());
        assertEquals(1, subquery.path("row_count").asInt());
    }

    @Test
    void interactiveTierTruncatesLargeResult() throws Exception {
        installAdminRun();
        ReflectionTestUtils.setField(tools, "marketDbQuerySourceSelector",
                new MarketDbQuerySourceSelector(embeddedDuckDb(), null, false));

        JsonNode body = read(tools.queryMarketDb(
                "SELECT i FROM range(200) t(i)", "INTERACTIVE"));

        assertTrue(body.path("ok").asBoolean(), body.toString());
        assertTrue(body.path("truncated").asBoolean());
        assertEquals(100, body.path("row_count").asInt());
        assertEquals(100, body.path("rows").size());
    }

    private void installAdminRun() {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setExt("{\"is_admin\":true}");
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run);
    }

    private JsonNode read(String json) throws Exception {
        return objectMapper.readTree(json);
    }

    /**
     * 内存 DuckDB 数据源。执行器发出的 PostgreSQL 语句超时设置被忽略，
     * 这样 CTE / 子查询可以在没有真实 PostgreSQL 的情况下跑通。
     */
    private static DataSource embeddedDuckDb() {
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return wrapConnection(DriverManager.getConnection("jdbc:duckdb:"));
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return getConnection();
            }

            @Override
            public PrintWriter getLogWriter() {
                return null;
            }

            @Override
            public void setLogWriter(PrintWriter out) {
            }

            @Override
            public void setLoginTimeout(int seconds) {
            }

            @Override
            public int getLoginTimeout() {
                return 0;
            }

            @Override
            public Logger getParentLogger() throws SQLFeatureNotSupportedException {
                return Logger.getLogger("global");
            }

            @Override
            public <T> T unwrap(Class<T> iface) throws SQLException {
                throw new SQLException("unwrap not supported");
            }

            @Override
            public boolean isWrapperFor(Class<?> iface) {
                return false;
            }
        };
    }

    private static Connection wrapConnection(Connection raw) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new JdbcHandler(raw) {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("createStatement".equals(method.getName()) && method.getParameterCount() == 0) {
                            return wrapStatement((Statement) method.invoke(raw));
                        }
                        if ("setReadOnly".equals(method.getName())) {
                            try {
                                return method.invoke(raw, args);
                            } catch (InvocationTargetException ignored) {
                                return null;
                            }
                        }
                        return super.invoke(proxy, method, args);
                    }
                });
    }

    private static Statement wrapStatement(Statement raw) {
        return (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                new JdbcHandler(raw) {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("execute".equals(method.getName())
                                && args != null
                                && args.length == 1
                                && args[0] instanceof String sql
                                && sql.startsWith("SET LOCAL statement_timeout")) {
                            return false;
                        }
                        return super.invoke(proxy, method, args);
                    }
                });
    }

    private static class JdbcHandler implements InvocationHandler {
        private final Object target;

        JdbcHandler(Object target) {
            this.target = target;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        }
    }
}
