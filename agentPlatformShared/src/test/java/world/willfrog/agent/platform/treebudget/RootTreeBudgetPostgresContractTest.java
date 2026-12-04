package world.willfrog.agent.platform.treebudget;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import world.willfrog.agent.platform.mapper.RootTreeBudgetMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 只在提供隔离 PostgreSQL 连接串时执行的真实事务与并发合同。 */
class RootTreeBudgetPostgresContractTest {
    private SqlSessionFactory sessions;

    @Test
    void reservationIsAtomicIdempotentAndReleasable() throws Exception {
        String dsn = System.getenv("AF_STAGE5A_PG_DSN");
        assumeTrue(dsn != null && !dsn.isBlank(), "未提供 AF_STAGE5A_PG_DSN：根树额度真库合同尚未验证");
        String schema = "tree_budget_" + UUID.randomUUID().toString().replace("-", "");
        PGSimpleDataSource admin = source(dsn, null);
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        try {
            PGSimpleDataSource scoped = source(dsn, schema);
            installSchema(scoped);
            sessions = sessions(scoped);
            try (var connection = scoped.getConnection(); var statement = connection.createStatement()) {
                statement.execute("INSERT INTO alphafrog_agent_run(id) VALUES ('root-a'), ('root-b')");
            }

            assertThat((Object) tx(store -> store.reserve("root-a", "llm-1", RootTreeBudgetStore.Kind.LLM_CALL, 1)))
                    .isEqualTo(RootTreeBudgetStore.State.RESERVED);
            assertThat((Object) tx(store -> store.reserve("root-a", "llm-1", RootTreeBudgetStore.Kind.LLM_CALL, 1)))
                    .isEqualTo(RootTreeBudgetStore.State.RESERVED);
            assertThat((Object) tx(store -> store.reserve("root-a", "llm-2", RootTreeBudgetStore.Kind.LLM_CALL, 1)))
                    .isEqualTo(RootTreeBudgetStore.State.REJECTED);
            assertThat((Object) tx(store -> store.confirm("llm-1"))).isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
            assertThat((Object) tx(store -> store.confirm("llm-1"))).isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
            assertThatThrownBy(() -> tx(store -> store.release("llm-1")))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> tx(store -> store.reserve("root-b", "llm-1", RootTreeBudgetStore.Kind.LLM_CALL, 1)))
                    .isInstanceOf(IllegalStateException.class);

            assertThat((Object) tx(store -> store.reserve("root-a", "node-1", RootTreeBudgetStore.Kind.ACTIVE_NODE, 1)))
                    .isEqualTo(RootTreeBudgetStore.State.RESERVED);
            assertThat((Object) tx(store -> store.confirm("node-1"))).isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
            assertThat((Object) tx(store -> store.release("node-1"))).isEqualTo(RootTreeBudgetStore.State.RELEASED);
            assertThat((Object) tx(store -> store.release("node-1"))).isEqualTo(RootTreeBudgetStore.State.RELEASED);
            assertThat((Object) tx(store -> store.reserve("root-a", "wait-1", RootTreeBudgetStore.Kind.EXTERNAL_WAIT, 1)))
                    .isEqualTo(RootTreeBudgetStore.State.RESERVED);
            assertThat((Object) tx(store -> store.release("wait-1"))).isEqualTo(RootTreeBudgetStore.State.RELEASED);
            assertThat((Object) tx(store -> store.snapshot("root-a")))
                    .isEqualTo(new RootTreeBudgetStore.Snapshot(1, 0, 0, 0));
            assertThatThrownBy(() -> tx(store -> store.reserve("missing", "bad-1", RootTreeBudgetStore.Kind.TOOL_CALL, 1)))
                    .isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> tx(store -> store.reserve("root-a", "bad-2", RootTreeBudgetStore.Kind.TOOL_CALL, 0)))
                    .isInstanceOf(IllegalArgumentException.class);

            // 两个子 Run 同时争同一根树最后一个额度，只能有一个被接纳。
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch start = new CountDownLatch(1);
                var first = pool.submit(() -> {
                    start.await();
                    return tx(store -> store.reserve("root-a", "tool-child-a", RootTreeBudgetStore.Kind.TOOL_CALL, 1));
                });
                var second = pool.submit(() -> {
                    start.await();
                    return tx(store -> store.reserve("root-a", "tool-child-b", RootTreeBudgetStore.Kind.TOOL_CALL, 1));
                });
                start.countDown();
                assertThat(first.get(10, TimeUnit.SECONDS) == RootTreeBudgetStore.State.RESERVED
                        ^ second.get(10, TimeUnit.SECONDS) == RootTreeBudgetStore.State.RESERVED).isTrue();
            } finally {
                pool.shutdownNow();
            }
            assertThat(tx(store -> store.snapshot("root-a")).toolCalls()).isEqualTo(1);
        } finally {
            try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void reserveConfirmedAllowsExactlyTheLimitUnderConcurrency() throws Exception {
        String dsn = System.getenv("AF_STAGE5A_PG_DSN");
        assumeTrue(dsn != null && !dsn.isBlank(), "未提供 AF_STAGE5A_PG_DSN：根树额度真库合同尚未验证");
        String schema = "tree_budget_confirmed_" + UUID.randomUUID().toString().replace("-", "");
        PGSimpleDataSource admin = source(dsn, null);
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        try {
            PGSimpleDataSource scoped = source(dsn, schema);
            installSchema(scoped);
            sessions = sessions(scoped);
            try (var connection = scoped.getConnection(); var statement = connection.createStatement()) {
                statement.execute("INSERT INTO alphafrog_agent_run(id) VALUES ('root-a')");
            }

            long confirmed = 0;
            long rejected = 0;
            ExecutorService pool = Executors.newFixedThreadPool(10);
            try {
                CountDownLatch start = new CountDownLatch(1);
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<RootTreeBudgetStore.State>>();
                for (int i = 0; i < 10; i++) {
                    String operationId = "tool-" + i;
                    tasks.add(pool.submit(() -> {
                        start.await();
                        return tx(store -> store.reserveConfirmed("root-a", operationId,
                                RootTreeBudgetStore.Kind.TOOL_CALL, 5));
                    }));
                }
                start.countDown();
                String winningOperationId = null;
                for (int i = 0; i < tasks.size(); i++) {
                    RootTreeBudgetStore.State state = tasks.get(i).get(20, TimeUnit.SECONDS);
                    if (state == RootTreeBudgetStore.State.CONFIRMED) {
                        confirmed++;
                        if (winningOperationId == null) {
                            winningOperationId = "tool-" + i;
                        }
                    } else if (state == RootTreeBudgetStore.State.REJECTED) {
                        rejected++;
                    }
                }
                assertThat(confirmed).isEqualTo(5);
                assertThat(rejected).isEqualTo(5);
                // 重放必须挑一个真的抢到名额的操作：拒绝路径会删掉操作记录，
                // 重放被拒绝过的编号会按当时的额度重新判定，不能用固定编号赌线程顺序。
                String replayOperationId = winningOperationId;
                assertThat(replayOperationId).isNotNull();
                assertThat(tx(store -> store.snapshot("root-a")).toolCalls()).isEqualTo(5);
                assertThat((Object) tx(store -> store.reserveConfirmed("root-a", replayOperationId,
                        RootTreeBudgetStore.Kind.TOOL_CALL, 5)))
                        .isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
            } finally {
                pool.shutdownNow();
            }
            long snapshotCount = tx(store -> store.snapshot("root-a")).toolCalls();
            assertThat(snapshotCount).isEqualTo(5);
            assertThat((Object) tx(store -> store.reserveConfirmed("root-a", "tool-10",
                    RootTreeBudgetStore.Kind.TOOL_CALL, 0)))
                    .isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
            assertThat(tx(store -> store.snapshot("root-a")).toolCalls()).isEqualTo(5);
            long confirmedOperations = countConfirmedToolCalls(scoped, "root-a");
            assertThat(confirmedOperations).isEqualTo(5);
            // 给第三节点装配 BUDGET_CONCURRENCY 记录留一行机器可读的实测值。
            System.out.println("P7_CONCURRENCY attempts=10 limit=5 succeeded=" + confirmed
                    + " rejected=" + rejected + " confirmed_operations=" + confirmedOperations
                    + " snapshot_count=" + snapshotCount + " error_count=0");
        } finally {
            try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void budgetsOfTwoRootTreesAreIndependent() throws Exception {
        String dsn = System.getenv("AF_STAGE5A_PG_DSN");
        assumeTrue(dsn != null && !dsn.isBlank(), "未提供 AF_STAGE5A_PG_DSN：根树额度真库合同尚未验证");
        String schema = "tree_budget_isolated_" + UUID.randomUUID().toString().replace("-", "");
        PGSimpleDataSource admin = source(dsn, null);
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        try {
            PGSimpleDataSource scoped = source(dsn, schema);
            installSchema(scoped);
            sessions = sessions(scoped);
            try (var connection = scoped.getConnection(); var statement = connection.createStatement()) {
                statement.execute("INSERT INTO alphafrog_agent_run(id) VALUES ('root-x'), ('root-y')");
            }

            long confirmed = 0;
            long rejected = 0;
            ExecutorService pool = Executors.newFixedThreadPool(10);
            try {
                CountDownLatch start = new CountDownLatch(1);
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<RootTreeBudgetStore.State>>();
                for (int i = 0; i < 10; i++) {
                    String rootRunId = i % 2 == 0 ? "root-x" : "root-y";
                    String operationId = rootRunId + "-tool-" + (i / 2);
                    tasks.add(pool.submit(() -> {
                        start.await();
                        return tx(store -> store.reserveConfirmed(rootRunId, operationId,
                                RootTreeBudgetStore.Kind.TOOL_CALL, 5));
                    }));
                }
                start.countDown();
                for (var task : tasks) {
                    RootTreeBudgetStore.State state = task.get(20, TimeUnit.SECONDS);
                    if (state == RootTreeBudgetStore.State.CONFIRMED) {
                        confirmed++;
                    } else if (state == RootTreeBudgetStore.State.REJECTED) {
                        rejected++;
                    }
                }
                // 两棵根树各发 5 个调用、各带额度 5：10 个调用全部成功。
                assertThat(confirmed).isEqualTo(10);
                assertThat(rejected).isZero();
            } finally {
                pool.shutdownNow();
            }
            assertThat(tx(store -> store.snapshot("root-x")).toolCalls()).isEqualTo(5);
            assertThat(tx(store -> store.snapshot("root-y")).toolCalls()).isEqualTo(5);

            // 每棵树再加一个调用，只被自己的上限拒绝，另一棵树的额度与计数不受影响。
            assertThat((Object) tx(store -> store.reserveConfirmed("root-x", "root-x-tool-5",
                    RootTreeBudgetStore.Kind.TOOL_CALL, 5)))
                    .isEqualTo(RootTreeBudgetStore.State.REJECTED);
            assertThat((Object) tx(store -> store.reserveConfirmed("root-y", "root-y-tool-5",
                    RootTreeBudgetStore.Kind.TOOL_CALL, 5)))
                    .isEqualTo(RootTreeBudgetStore.State.REJECTED);
            long rootXCount = tx(store -> store.snapshot("root-x")).toolCalls();
            long rootYCount = tx(store -> store.snapshot("root-y")).toolCalls();
            assertThat(rootXCount).isEqualTo(5);
            assertThat(rootYCount).isEqualTo(5);
            System.out.println("P7_TWO_ROOTS root_x_tool_calls=" + rootXCount
                    + " root_y_tool_calls=" + rootYCount
                    + " root_x_extra_rejected=true root_y_extra_rejected=true isolated=true");
        } finally {
            try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static long countConfirmedToolCalls(PGSimpleDataSource source, String rootRunId) throws Exception {
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM alphafrog_agent_run_tree_budget_operation"
                             + " WHERE root_run_id = ? AND kind = 'TOOL_CALL' AND state = 'CONFIRMED'")) {
            statement.setString(1, rootRunId);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private <T> T tx(Function<RootTreeBudgetStore, T> action) {
        try (SqlSession session = sessions.openSession(false)) {
            RootTreeBudgetStore store = new MybatisRootTreeBudgetStore(session.getMapper(RootTreeBudgetMapper.class));
            T result = action.apply(store);
            session.commit();
            return result;
        }
    }

    private static PGSimpleDataSource source(String dsn, String schema) {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(dsn.startsWith("jdbc:") ? dsn : "jdbc:" + dsn);
        source.setUser(System.getenv("AF_STAGE5A_PG_USER"));
        source.setPassword(System.getenv("AF_STAGE5A_PG_PASSWORD"));
        if (schema != null) source.setCurrentSchema(schema);
        return source;
    }

    private static void installSchema(PGSimpleDataSource source) throws Exception {
        String migration = Files.readString(Path.of("../migrate/migrations/upgrades/v1.5/019_agent_run_tree_budget.sql"));
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE alphafrog_agent_run(id VARCHAR(64) PRIMARY KEY)");
            for (String sql : migration.split(";")) {
                if (!sql.isBlank()) statement.execute(sql);
            }
        }
    }

    private static SqlSessionFactory sessions(PGSimpleDataSource source) throws Exception {
        Configuration config = new Configuration(new Environment("tree-budget-pg", new JdbcTransactionFactory(), source));
        String resource = "mapper/RootTreeBudgetMapper.xml";
        try (InputStream xml = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(xml, config, resource, config.getSqlFragments()).parse();
        }
        return new SqlSessionFactoryBuilder().build(config);
    }
}
