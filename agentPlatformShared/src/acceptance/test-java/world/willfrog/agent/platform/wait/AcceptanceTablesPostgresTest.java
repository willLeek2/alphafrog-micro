package world.willfrog.agent.platform.wait;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.postgresql.ds.PGSimpleDataSource;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AcceptanceReleasePointMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.MigrationStatements;
import world.willfrog.agent.platform.mapper.Stage3MigrationPlan;
import world.willfrog.agent.platform.model.AgentRunStatus;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 7 张测试控制表在真实 PostgreSQL 上的结构合同，以及 032 删除、下行重建空表脚本的演练。
 *
 * <p>只在给了外部连接串时才执行，环境变量与 {@link Stage3WaitContractPostgresTest} 相同
 * （{@code AF_STAGE3_PG_DSN}、{@code AF_STAGE3_PG_USER}、{@code AF_STAGE3_PG_PASSWORD}；缺连接串时跳过，
 * {@code AF_STAGE3_PG_REQUIRED} 让缺连接串变成失败）。本机禁止起 Docker，证据要在负责人授权的外部
 * PostgreSQL 上执行。</p>
 *
 * <p>这些表只服务阶段三的验收控制记录，本次改造起只有 {@code beta-acceptance} 构建里的代码还读写它们，
 * 032 会把它们从正式库里删掉。所以本类运行在 032 之前的结构上：升级链到 025、007…021 与 027 整份重跑
 * 两遍、之后的一次性脚本只应用到 031（见 {@link Stage3MigrationPlan#oneShotScriptsKeepingTestTables()}），
 * 7 张表还在。默认构建的 {@link Stage3WaitContractPostgresTest} 应用到 032，不再带这些表的用例。</p>
 *
 * <p>做法：建一个临时 schema，确认连接落在里面之后再应用脚本，在 {@code setUp} 里核对 7 张表的结构
 * （共用 schema 的用例之间没有固定顺序，「表还是空的」只能在这里断言），再用真的映射语句与约束反例
 * 执行用例。删除与重建的演练另开第二个临时 schema：升到 032 之前，整份执行 032，7 张表都不在；
 * 整份执行下行重建空表脚本，结构原样回来；再执行一次 032，确认二次删除不报错。全程只碰临时 schema，
 * 残留的 schema 名字都带 {@code acceptance_tables_} 前缀，可以直接删掉。</p>
 */
class AcceptanceTablesPostgresTest {

    private static final String SCHEMA = "acceptance_tables_" + UUID.randomUUID().toString().replace("-", "");
    private static final int CONCURRENT_THREADS = 4;

    /** 005 至 017 建的 7 张测试控制表；032 删的就是它们。 */
    private static final List<String> TABLES = List.of(
            "alphafrog_agent_tool_job_fault_injection",
            "alphafrog_agent_run_acceptance_fixture",
            "alphafrog_agent_run_release_point",
            "alphafrog_agent_run_acceptance_fixture_call",
            "alphafrog_agent_run_acceptance_fixture_scenario",
            "alphafrog_agent_run_acceptance_fixture_policy",
            "alphafrog_agent_run_acceptance_fixture_rule_hit");

    private static final String TABLE_COUNT_SQL = "SELECT count(*) FROM information_schema.tables "
            + "WHERE table_schema = current_schema() AND table_name IN ("
            + TABLES.stream().map(name -> "'" + name + "'").collect(Collectors.joining(", ")) + ")";

    private static Stage3WaitContractPostgresTest.Target target;
    private static Schema pg;
    private static SqlSessionFactory sqlSessionFactory;

    // ==================== 起停 ====================

    @BeforeAll
    static void setUp() throws Exception {
        String dsn = System.getenv("AF_STAGE3_PG_DSN");
        if (dsn == null || dsn.isBlank()) {
            // 正式出证据时把 AF_STAGE3_PG_REQUIRED 置上：那时缺连接串是配置错误，必须是一条红色用例。
            // 没有这个开关就跳过：本机禁止起 Docker，开发机上执行不了真库，跳过才不至于把红当常态。
            if (flag("AF_STAGE3_PG_REQUIRED")) {
                throw new IllegalStateException(
                        "AF_STAGE3_PG_REQUIRED 已经要求真库验证，但没有给 AF_STAGE3_PG_DSN");
            }
            Assumptions.assumeTrue(false,
                    "未提供 AF_STAGE3_PG_DSN：7 张测试控制表的真库验证要在负责人授权的 PostgreSQL 上执行，本机不执行");
        }
        target = Stage3WaitContractPostgresTest.resolveTarget(dsn);
        createSchema(SCHEMA);
        pg = new Schema(open(target, SCHEMA));
        // 先确认连接真的落在本次随机临时 schema 里再动任何脚本：连接串自带 currentSchema 或
        // search_path 参数时，后面的建表与升级会写到别的 schema，而报告看起来仍然是通过的。
        assertThat(pg.currentSchema()).as("所有连接都必须落在本次随机临时 schema 里").isEqualTo(SCHEMA);
        migrateKeepingTestTables(pg);
        assertTestTablesShape(pg);
        sqlSessionFactory = buildSessionFactory(pg.source());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (target != null) {
            dropSchema(SCHEMA);
        }
    }

    // ==================== 验收控制记录与放行点 ====================

    @Test
    void acceptanceFixturePairsEnablementUseAndIdentity() throws Exception {
        String insert = "INSERT INTO alphafrog_agent_run_acceptance_fixture (fixture_id, lane_id, "
                + "traffic_scope_id, deployment_version, scenario_id, model_script_json, expires_at, "
                + "enabled, enabled_at, use_count, last_used_at) VALUES ";
        String expires = "CURRENT_TIMESTAMP + interval '1 day'";
        String ready = "'fx-1', 'lane-a', 'lane-a', 'gen-1', 'scenario-a', '{}'::jsonb, " + expires
                + ", TRUE, CURRENT_TIMESTAMP, 0, NULL";
        pg.execute(insert + "(" + ready + ")");
        // 启用与启用时间成对：只写一个都会被拒，因为「这条验收控制记录什么时候被打开的」必须说得清。
        pg.expectRejected(insert + "('fx-2', 'lane-a', 'lane-a', 'gen-1', 'scenario-a', '{}'::jsonb, "
                        + expires + ", TRUE, NULL, 0, NULL)",
                "alphafrog_agent_run_acceptance_fixture_enablement_check");
        pg.expectRejected(insert + "('fx-3', 'lane-a', 'lane-a', 'gen-1', 'scenario-a', '{}'::jsonb, "
                        + expires + ", FALSE, CURRENT_TIMESTAMP, 0, NULL)",
                "alphafrog_agent_run_acceptance_fixture_enablement_check");
        // 使用次数与最后一次使用时间成对：证据里「用过几次、最后一次什么时候」不能只留一半。
        pg.expectRejected(insert + "('fx-4', 'lane-a', 'lane-a', 'gen-1', 'scenario-a', '{}'::jsonb, "
                        + expires + ", TRUE, CURRENT_TIMESTAMP, 0, CURRENT_TIMESTAMP)",
                "alphafrog_agent_run_acceptance_fixture_use_check");
        pg.expectRejected(insert + "('fx-5', 'lane-a', 'lane-a', 'gen-1', 'scenario-a', '{}'::jsonb, "
                        + expires + ", TRUE, CURRENT_TIMESTAMP, 3, NULL)",
                "alphafrog_agent_run_acceptance_fixture_use_check");
        // 同一个泳道、同一个部署代际下，一个编号只能有一份验收控制记录：查回来的内容必须唯一。
        pg.expectRejected(insert + "(" + ready + ")", "alphafrog_agent_run_acceptance_fixture_identity_key");
        // 换个泳道或换个代际，同一个编号可以各有各的一份：作用域必须按泳道与代际分开。
        pg.execute(insert + "('fx-1', 'lane-b', 'lane-b', 'gen-1', 'scenario-a', '{}'::jsonb, "
                + expires + ", TRUE, CURRENT_TIMESTAMP, 0, NULL)");
        pg.execute(insert + "('fx-1', 'lane-a', 'lane-a', 'gen-2', 'scenario-a', '{}'::jsonb, "
                + expires + ", TRUE, CURRENT_TIMESTAMP, 0, NULL)");
    }

    @Test
    void aReleasePointIsOpenedOnlyByWritingTheTimeAndWhoOpenedItTogether() throws Exception {
        String insert = "INSERT INTO alphafrog_agent_run_release_point (run_id, release_key, lane_id, "
                + "deployment_version) VALUES ";
        createRun("run-release");
        // 行还没建出来时按「没放行」处理：验收策略点名的放行点必须先由控制面建出来。
        assertThat(pg.count("SELECT count(*) FROM alphafrog_agent_run_release_point "
                + "WHERE run_id = 'run-release'")).isZero();
        assertThat(openReleasePoints("run-release", "point-a"))
                .as("还没有这一行时读回来是「没放行」").isZero();
        pg.execute(insert + "('run-release', 'point-a', 'lane-a', 'gen-1')");
        assertThat(pg.count("SELECT count(*) FROM alphafrog_agent_run_release_point "
                + "WHERE run_id = 'run-release' AND release_key = 'point-a' AND opened_at IS NULL"))
                .as("建出来但没标放行时仍是等待态").isEqualTo(1);
        assertThat(openReleasePoints("run-release", "point-a"))
                .as("建出来但没标放行：Agent 侧那条读语句也读成「没放行」").isZero();
        // 放行时刻与放行人成对：只写一半都要被拒，放行的证据说不清就不算放行。
        pg.expectRejected("UPDATE alphafrog_agent_run_release_point SET opened_at = CURRENT_TIMESTAMP "
                        + "WHERE run_id = 'run-release' AND release_key = 'point-a'",
                "alphafrog_agent_run_release_point_open_check");
        pg.expectRejected("INSERT INTO alphafrog_agent_run_release_point (run_id, release_key, lane_id, "
                        + "deployment_version, opened_by) VALUES ('run-release', 'point-c', 'lane-a', "
                        + "'gen-1', 'control-plane')",
                "alphafrog_agent_run_release_point_open_check");
        // 同一个 Run 的同一个放行点只能有一行：查回来的是哪一行必须唯一。
        pg.expectRejected(insert + "('run-release', 'point-a', 'lane-b', 'gen-2')",
                "alphafrog_agent_run_release_point_identity_key");
        // 放行点挂在一条不存在的 Run 上要被外键拒掉。
        pg.expectRejected(insert + "('run-release-missing', 'point-a', 'lane-a', 'gen-1')",
                "alphafrog_agent_run_release_point_run_id_fkey");
        // 控制面把点标成已放行之后，Agent 侧那条读语句读到的就是已放行；重复读一样（按许可读）。
        pg.execute("UPDATE alphafrog_agent_run_release_point SET opened_at = CURRENT_TIMESTAMP, "
                + "opened_by = 'control-plane' WHERE run_id = 'run-release' "
                + "AND release_key = 'point-a'");
        assertThat(openReleasePoints("run-release", "point-a"))
                .as("标了放行时刻之后读成已放行").isEqualTo(1);
        assertThat(openReleasePoints("run-release", "point-a"))
                .as("按许可读：同一条读语句再读一次结果不变").isEqualTo(1);
        assertThat(pg.count("SELECT count(*) FROM alphafrog_agent_run_release_point "
                + "WHERE run_id = 'run-release' AND release_key = 'point-a' "
                + "AND opened_at IS NOT NULL AND opened_by = 'control-plane'"))
                .as("放行之后这一行同时带着时刻与放行人").isEqualTo(1);
        // 另一个放行点不受影响：一条策略点几个点，放哪个点由控制面一个一个决定。
        pg.execute(insert + "('run-release', 'point-b', 'lane-a', 'gen-1')");
        assertThat(openReleasePoints("run-release", "point-b"))
                .as("同一个 Run 的另一个点还没标，就是没放行").isZero();
        assertThat(pg.count("SELECT count(*) FROM alphafrog_agent_run_release_point "
                + "WHERE run_id = 'run-release' AND opened_at IS NULL")).isEqualTo(1);
    }

    /** Agent 侧那条读语句：走真的映射语句，测试里不另写一份 SQL。 */
    private static int openReleasePoints(String runId, String releaseKey) {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            return session.getMapper(AcceptanceReleasePointMapper.class)
                    .countOpened(runId, releaseKey);
        }
    }

    // ==================== 验收控制记录的调用身份与放行规则 ====================

    /**
     * 同一次调用重启后重领，拿回同一个回复。
     *
     * <p>这里执行的是验收控制记录认领用的那一条语句（服务端 {@code FixtureCallStore} 发的是同一条）：
     * 两个唯一键分别保证「一次调用只领一个回复」与「一个回复只被一次调用领走」。所以进程重启之后，
     * 同一个调用身份再报一次也只读回原来那一行——这正是「停掉 Agent 再恢复」这类验收能测出来的依据。</p>
     */
    @Test
    void aClaimBelongsToItsCallIdentitySoARestartGetsTheSameTurn() throws Exception {
        String runId = "run-fixture-restart";
        String firstCall = "stage=node;memberSeq=0;nodeId=n1";
        String secondCall = "stage=node;memberSeq=1;nodeId=n1";

        assertThat(insertClaim(runId, firstCall, 0)).isEqualTo(1);
        // 重启之后：同一个身份又来领，即使这次想领下一个回合，也只会读回原来那一行。
        assertThat(insertClaim(runId, firstCall, 1)).isZero();
        assertThat(claimedTurnOf(runId, firstCall)).isZero();
        // 另一个身份去领已经被领走的回合：领不到，只能换下一个声明的回合。
        assertThat(insertClaim(runId, secondCall, 0)).isZero();
        assertThat(insertClaim(runId, secondCall, 1)).isEqualTo(1);
        assertThat(claimedTurnOf(runId, secondCall)).isEqualTo(1);
        assertThat(claimRowCount(runId)).isEqualTo(2);
    }

    /** 四个线程同时用同一个身份领同一个回合：只有一条写得进去，读回来还是那个回合。 */
    @Test
    void oneIdentityClaimingUnderConcurrencyWritesExactlyOneRow() throws Exception {
        String runId = "run-fixture-race";
        String call = "stage=node;memberSeq=0;nodeId=n1";

        List<Integer> inserted = runConcurrently(CONCURRENT_THREADS,
                ignored -> insertClaimQuietly(runId, call, 0));

        assertThat(inserted.stream().filter(rows -> rows == 1).count())
                .as("四条并发写入里只有一条真的落库")
                .isEqualTo(1);
        assertThat(inserted).as("没写进去的那三条如实返回零")
                .filteredOn(rows -> rows == 0).hasSize(CONCURRENT_THREADS - 1);
        assertThat(claimRowCount(runId)).isEqualTo(1);
        assertThat(claimedTurnOf(runId, call)).isZero();
    }

    /**
     * 验收控制记录写错字段名时，规则一条成员都打不中：命中的记录留在库里，终态核对按它点名。
     *
     * <p>一条规则在整条 Run 里只绑一个目标：同一个目标重复记只留一行，换个目标会撞唯一键；
     * 被点名的动作有没有真的落到这条成员身上，是第二个时刻单独写的。</p>
     */
    @Test
    void aRuleHitIsRecordedOnceAndTheRunEndVerdictCarriesTheCounts() throws Exception {
        String runId = "run-fixture-policy";
        insertScenario(runId);
        assertThat(insertPolicy(runId)).isEqualTo(1);
        assertThat(insertPolicy(runId)).as("同一条 Run 的策略快照只留一份").isZero();

        assertThat(insertRuleHit(runId, 0, 0)).isEqualTo(1);
        assertThat(insertRuleHit(runId, 0, 0)).as("同一个目标重复记只留一行").isZero();
        assertThat(insertRuleHit(runId, 0, 1))
                .as("同一条规则换一个目标：撞唯一键，写不进去").isZero();
        pg.expectRejected(insertRuleHitSql(runId, 0, 1),
                "alphafrog_agent_run_acceptance_fixture_rule_hit_key");
        assertThat(insertRuleHit(runId, 1, 1)).as("另一条规则可以有它自己的目标").isEqualTo(1);
        assertThat(pg.count("SELECT count(*) FROM alphafrog_agent_run_acceptance_fixture_rule_hit"
                + " WHERE run_id = '" + runId + "'")).isEqualTo(2);

        // 第二个时刻：动作真的落到这条成员身上时才写结果与时刻，两者成对。
        pg.execute("UPDATE alphafrog_agent_run_acceptance_fixture_rule_hit"
                + " SET action_settled_at = CURRENT_TIMESTAMP, action_outcome = 'hold_waiting',"
                + " action_detail = '在放行点 point-a 上等'"
                + " WHERE run_id = '" + runId + "' AND rule_index = 0");
        assertThat(pg.string("SELECT action_outcome FROM alphafrog_agent_run_acceptance_fixture_rule_hit"
                + " WHERE run_id = '" + runId + "' AND rule_index = 0")).isEqualTo("hold_waiting");
        pg.expectRejected("UPDATE alphafrog_agent_run_acceptance_fixture_rule_hit"
                        + " SET action_outcome = 'unknown' WHERE run_id = '" + runId + "' AND rule_index = 1",
                "alphafrog_agent_run_acceptance_fixture_rule_hit_outcome_check");
        pg.expectRejected("UPDATE alphafrog_agent_run_acceptance_fixture_rule_hit"
                        + " SET action_outcome = 'hold_waiting'"
                        + " WHERE run_id = '" + runId + "' AND rule_index = 1",
                "alphafrog_agent_run_acceptance_fixture_rule_hit_settled_check");
        pg.expectRejected("UPDATE alphafrog_agent_run_acceptance_fixture_rule_hit"
                        + " SET action_settled_at = CURRENT_TIMESTAMP"
                        + " WHERE run_id = '" + runId + "' AND rule_index = 1",
                "alphafrog_agent_run_acceptance_fixture_rule_hit_settled_check");

        // 终态核对把结论写回场景行：脚本与规则两路都在这一行上，动作没生效的规则单独计数。
        pg.execute("UPDATE alphafrog_agent_run_acceptance_fixture_scenario"
                + " SET verdict = 'script_incomplete', claimed_turn_count = 1, required_missing_count = 0,"
                + " policy_rule_count = 2, policy_hit_rule_count = 1, policy_missing_count = 1,"
                + " policy_unapplied_count = 0,"
                + " policy_detail = '第 1 条规则（fail，选择器 memberSeq=5;nodeId=n9）'"
                + " WHERE run_id = '" + runId + "'");
        assertThat(pg.string("SELECT policy_detail FROM alphafrog_agent_run_acceptance_fixture_scenario"
                + " WHERE run_id = '" + runId + "'")).contains("memberSeq=5;nodeId=n9");
        pg.expectRejected("UPDATE alphafrog_agent_run_acceptance_fixture_scenario"
                + " SET policy_unapplied_count = '两条' WHERE run_id = '" + runId + "'",
                null);

        // 认不出的结论写不进去：以后加结论取值时，旧代码写出来的行不会悄悄混进证据里。
        pg.expectRejected("UPDATE alphafrog_agent_run_acceptance_fixture_scenario"
                        + " SET verdict = 'unknown' WHERE run_id = '" + runId + "'",
                "alphafrog_agent_run_acceptance_fixture_scenario_verdict_check");
    }

    /** 认领语句的写法：与服务端 {@code FixtureCallStore} 发出的那条完全一致。 */
    private static String claimStatement(String runId, String callIdentity, int turnIndex) {
        return "INSERT INTO alphafrog_agent_run_acceptance_fixture_call"
                + " (run_id, fixture_id, scenario_id, call_identity, call_stage, turn_index,"
                + " script_digest, declared_for, optional_turn)"
                + " VALUES ('" + runId + "', 'fx-probe', 'scenario-probe', '" + callIdentity + "', 'NODE',"
                + " " + turnIndex + ", '" + "d".repeat(64) + "', '声明的原文', FALSE)"
                + " ON CONFLICT DO NOTHING";
    }

    private static int insertClaim(String runId, String callIdentity, int turnIndex) throws Exception {
        try (Connection connection = pg.source().getConnection();
             Statement statement = connection.createStatement()) {
            return statement.executeUpdate(claimStatement(runId, callIdentity, turnIndex));
        }
    }

    /** 并发用例里用的那一份：`IntFunction` 不许抛受检异常，这里把失败包成运行时异常。 */
    private static int insertClaimQuietly(String runId, String callIdentity, int turnIndex) {
        try {
            return insertClaim(runId, callIdentity, turnIndex);
        } catch (Exception e) {
            throw new IllegalStateException("并发认领时出错：" + e.getMessage(), e);
        }
    }

    private static long claimRowCount(String runId) throws Exception {
        return pg.count("SELECT count(*) FROM alphafrog_agent_run_acceptance_fixture_call"
                + " WHERE run_id = '" + runId + "'");
    }

    /** 这个调用身份当初领到的是哪一个回合。 */
    private static long claimedTurnOf(String runId, String callIdentity) throws Exception {
        return pg.count("SELECT turn_index FROM alphafrog_agent_run_acceptance_fixture_call"
                + " WHERE run_id = '" + runId + "' AND call_identity = '" + callIdentity + "'");
    }

    private static void insertScenario(String runId) throws Exception {
        pg.execute("INSERT INTO alphafrog_agent_run_acceptance_fixture_scenario"
                + " (run_id, fixture_id, scenario_id, script_digest, script_size, declarations_json,"
                + " required_turn_count, optional_turn_count)"
                + " VALUES ('" + runId + "', 'fx-probe', 'scenario-probe', '" + "e".repeat(64) + "', 1,"
                + " '[{\"turn\":0,\"stage\":\"answer\",\"optional\":false,\"scope\":{}}]'::jsonb, 1, 0)");
    }

    private static int insertPolicy(String runId) throws Exception {
        try (Connection connection = pg.source().getConnection();
             Statement statement = connection.createStatement()) {
            return statement.executeUpdate("INSERT INTO alphafrog_agent_run_acceptance_fixture_policy"
                    + " (run_id, fixture_id, scenario_id, policy_digest, rules_json, rule_count)"
                    + " VALUES ('" + runId + "', 'fx-probe', 'scenario-probe', '" + "f".repeat(64) + "',"
                    + " '[{\"index\":0,\"action\":\"holdUntilPoint\",\"selector\":\"memberSeq=0;nodeId=n1\"}]'::jsonb,"
                    + " 2) ON CONFLICT DO NOTHING");
        }
    }

    private static int insertRuleHit(String runId, int ruleIndex, int memberSeq) throws Exception {
        try (Connection connection = pg.source().getConnection();
             Statement statement = connection.createStatement()) {
            return statement.executeUpdate(insertRuleHitSql(runId, ruleIndex, memberSeq)
                    + " ON CONFLICT DO NOTHING");
        }
    }

    /** 命中行的写入语句：与服务端 {@code FixtureRuleHitStore.recordMatch} 发出的那条列一致。 */
    private static String insertRuleHitSql(String runId, int ruleIndex, int memberSeq) {
        return "INSERT INTO alphafrog_agent_run_acceptance_fixture_rule_hit"
                + " (run_id, rule_index, selector_text, action, group_id,"
                + " plan_generation, node_id, node_attempt, segment_sequence, model_turn,"
                + " member_seq, tool_call_id)"
                + " VALUES ('" + runId + "', " + ruleIndex + ", 'memberSeq=0;nodeId=n1',"
                + " 'holdUntilPoint', 9001, 7, 'n1', 1, 0, 0, " + memberSeq + ", 'call-" + memberSeq + "')";
    }

    /** 多线程同时做同一件事；每次调用各自开一个连接，和线上并发走的是同一条路。 */
    private static <T> List<T> runConcurrently(int threads, IntFunction<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        try {
            for (int index = 0; index < threads; index++) {
                int slot = index;
                futures.add(pool.submit(() -> {
                    startGate.await(10, TimeUnit.SECONDS);
                    return task.apply(slot);
                }));
            }
            startGate.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== 删除与重建的演练 ====================

    /**
     * 另开一个临时 schema 升到 032 之前，整份执行 032 后 7 张表都不在、其余表不动；
     * 整份执行下行重建空表脚本后结构原样回来；再执行一次 032，二次删除不报错。
     */
    @Test
    void droppingThenRebuildingTheSevenTablesKeepsTheShape() throws Exception {
        String drillSchema = "acceptance_tables_drill_" + UUID.randomUUID().toString().replace("-", "");
        createSchema(drillSchema);
        try {
            Schema drill = new Schema(open(target, drillSchema));
            assertThat(drill.currentSchema()).as("演练连接要落在它自己的临时 schema 里").isEqualTo(drillSchema);
            migrateKeepingTestTables(drill);
            assertTestTablesShape(drill);

            drill.executeScript(Stage3MigrationPlan.TEST_CONTROL_TABLES_CLEANUP_SCRIPT);
            assertThat(drill.count(TABLE_COUNT_SQL)).as("032 之后 7 张测试控制表都不在").isZero();
            assertThat(drill.count("SELECT count(*) FROM information_schema.tables "
                    + "WHERE table_schema = current_schema() AND table_name = 'alphafrog_agent_run'"))
                    .as("032 只删这 7 张表，业务表不动").isEqualTo(1);

            drill.executeWhole(Stage3MigrationPlan.step7TestTablesDowngradeScript(), "032 的下行重建空表脚本");
            assertTestTablesShape(drill);

            drill.executeScript(Stage3MigrationPlan.TEST_CONTROL_TABLES_CLEANUP_SCRIPT);
            assertThat(drill.count(TABLE_COUNT_SQL)).as("重建之后再执行一次 032，表再删一遍").isZero();
        } finally {
            dropSchema(drillSchema);
        }
    }

    // ==================== 迁移与结构检查 ====================

    /**
     * 与默认真库用例同一条升级路径，只是不应用到 032：真实升级链到 025，007…021 与 027 整份重跑
     * 两遍（第二遍要一样通过，证明脚本可重复执行），再把 032 之前的一次性脚本各整份执行一次。
     */
    private static void migrateKeepingTestTables(Schema schema) throws Exception {
        for (java.nio.file.Path path : Stage3MigrationPlan.upgradeChain()) {
            for (String statement : MigrationStatements.split(MigrationStatements.read(path))) {
                try {
                    schema.execute(statement);
                } catch (SQLException e) {
                    throw new IllegalStateException("升级链在这一份脚本上失败：" + path.getFileName(), e);
                }
            }
        }
        for (int round = 1; round <= 2; round++) {
            for (String script : Stage3MigrationPlan.rerunTwiceScripts()) {
                List<String> statements = MigrationStatements.split(MigrationStatements.read(script));
                assertThat(statements).as("脚本要能被切成可执行语句：" + script).isNotEmpty();
                for (String statement : statements) {
                    try {
                        schema.execute(statement);
                    } catch (SQLException e) {
                        throw new IllegalStateException(
                                "第 " + round + " 遍执行 " + script + " 失败：" + statement, e);
                    }
                }
            }
        }
        for (String name : Stage3MigrationPlan.oneShotScriptsKeepingTestTables()) {
            schema.executeScript(name);
        }
    }

    /**
     * 7 张表刚迁移完时的形状：脚本只加结构不写数据，约束与索引都要在。
     *
     * <p>它在 {@code setUp} 与演练里各执行一次，不是某一条用例的断言：共用 schema 的用例之间没有
     * 固定顺序。</p>
     */
    private static void assertTestTablesShape(Schema schema) throws Exception {
        // 005/006 故障注入表：只加结构不写数据；006 补的泳道标签列非空，控制身份索引按五列建。
        assertThat(schema.count("SELECT count(*) FROM alphafrog_agent_tool_job_fault_injection")).isZero();
        assertThat(schema.count("SELECT count(*) FROM information_schema.columns "
                + "WHERE table_schema = current_schema() "
                + "AND table_name = 'alphafrog_agent_tool_job_fault_injection' "
                + "AND column_name = 'traffic_scope_id' AND is_nullable = 'NO'"))
                .as("故障注入表要有非空的泳道标签列").isEqualTo(1);
        assertThat(schema.count("SELECT count(*) FROM pg_indexes WHERE schemaname = current_schema() "
                + "AND indexname IN ('idx_agent_tool_job_fault_pending', "
                + "'idx_agent_tool_job_fault_control_identity')"))
                .as("故障注入表的待处理索引与控制身份索引都要在").isEqualTo(2);
        assertThat(schema.count("SELECT count(*) FROM pg_constraint WHERE connamespace = "
                + "current_schema()::regnamespace AND conname IN ("
                + "'alphafrog_agent_tool_job_fault_identity_key', "
                + "'alphafrog_agent_tool_job_fault_checkpoint_check', "
                + "'alphafrog_agent_tool_job_fault_action_check', "
                + "'alphafrog_agent_tool_job_fault_consumption_check', "
                + "'alphafrog_agent_tool_job_fault_enablement_check')"))
                .as("故障注入表的身份、检查点、动作、消费与启用五条约束都要在").isEqualTo(5);
        // 014 那张验收控制记录表：脚本只加结构不写数据；三份内容都是 JSONB（读取时要按 JSON 取文本）；
        // 只对待用的行建索引，未启用的记录不进索引。
        assertThat(schema.count("SELECT count(*) FROM alphafrog_agent_run_acceptance_fixture")).isZero();
        assertThat(schema.count("SELECT count(*) FROM information_schema.columns "
                + "WHERE table_schema = current_schema() "
                + "AND table_name = 'alphafrog_agent_run_acceptance_fixture' "
                + "AND column_name IN ('plan_json', 'model_script_json', 'dispatch_policy_json') "
                + "AND data_type = 'jsonb'"))
                .as("验收控制记录表的三份内容列都应当是 JSONB").isEqualTo(3);
        assertThat(schema.count("SELECT count(*) FROM pg_indexes WHERE schemaname = current_schema() "
                + "AND indexname = 'idx_agent_run_acceptance_fixture_ready' "
                + "AND indexdef LIKE '%enabled%'"))
                .as("验收控制记录表要有只含待用行的索引").isEqualTo(1);
        // 015 那张放行点表：同样只加结构不写数据；放行的判断按「Run + 放行点」精确命中，
        // 没放行的行不进索引。
        assertThat(schema.count("SELECT count(*) FROM alphafrog_agent_run_release_point")).isZero();
        assertThat(schema.count("SELECT count(*) FROM pg_constraint WHERE connamespace = "
                + "current_schema()::regnamespace AND conname IN ("
                + "'alphafrog_agent_run_release_point_identity_key', "
                + "'alphafrog_agent_run_release_point_open_check')"))
                .as("放行点表要有「一个放行点一行」与「时刻与放行人成对」两条约束").isEqualTo(2);
        assertThat(schema.count("SELECT count(*) FROM pg_indexes WHERE schemaname = current_schema() "
                + "AND indexname = 'idx_agent_run_release_point_opened' "
                + "AND indexdef LIKE '%opened_at IS NOT NULL%'"))
                .as("放行点表要有只含已放行行的索引").isEqualTo(1);
        // 016/017 那几张表：认领、场景结论、策略快照与命中记录，都只加结构不写数据。
        for (String table : List.of("alphafrog_agent_run_acceptance_fixture_call",
                "alphafrog_agent_run_acceptance_fixture_scenario",
                "alphafrog_agent_run_acceptance_fixture_policy",
                "alphafrog_agent_run_acceptance_fixture_rule_hit")) {
            assertThat(schema.count("SELECT count(*) FROM " + table))
                    .as("刚升级完的表里不该有数据：" + table).isZero();
        }
        // 一组唯一约束撑起「谁拿了哪个回复」这件事：一次调用一行、一个回合一行、一条规则打中一条成员一行、
        // 每条 Run 的场景与策略各一份。少任何一条，两个进程同时跑同一条 Run 时就会出现重复消费或重复计账。
        assertThat(schema.count("SELECT count(*) FROM pg_constraint WHERE connamespace = "
                + "current_schema()::regnamespace AND conname IN ("
                + "'alphafrog_agent_run_acceptance_fixture_call_identity_key', "
                + "'alphafrog_agent_run_acceptance_fixture_call_turn_key', "
                + "'alphafrog_agent_run_acceptance_fixture_scenario_run_key', "
                + "'alphafrog_agent_run_acceptance_fixture_policy_run_key', "
                + "'alphafrog_agent_run_acceptance_fixture_rule_hit_key')"))
                .as("认领、场景、策略与命中记录都要有各自的唯一约束").isEqualTo(5);
        for (String table : List.of("alphafrog_agent_run_acceptance_fixture_scenario",
                "alphafrog_agent_run_acceptance_fixture_policy")) {
            String column = "alphafrog_agent_run_acceptance_fixture_scenario".equals(table)
                    ? "declarations_json" : "rules_json";
            assertThat(schema.count("SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_schema = current_schema() AND table_name = '" + table + "'"
                    + " AND column_name = '" + column + "' AND data_type = 'jsonb'"))
                    .as("快照列要是 JSONB：" + table + "." + column).isEqualTo(1);
        }
        assertThat(schema.count("SELECT count(*) FROM pg_constraint WHERE connamespace = "
                + "current_schema()::regnamespace"
                + " AND conname = 'alphafrog_agent_run_acceptance_fixture_scenario_verdict_check'"))
                .as("结论列要有取值约束：以后加结论取值时旧代码写出来的行不会悄悄混进证据").isEqualTo(1);
        // 命中记录这一张表分两个时刻写：打中了哪条成员、动作有没有真的落到它身上。
        assertThat(schema.count("SELECT count(*) FROM pg_constraint WHERE connamespace = "
                + "current_schema()::regnamespace AND conname IN ("
                + "'alphafrog_agent_run_acceptance_fixture_rule_hit_outcome_check', "
                + "'alphafrog_agent_run_acceptance_fixture_rule_hit_settled_check')"))
                .as("动作结果要有取值约束，且结果与时刻必须成对").isEqualTo(2);
        assertThat(schema.count("SELECT count(*) FROM information_schema.columns "
                + "WHERE table_schema = current_schema()"
                + " AND table_name = 'alphafrog_agent_run_acceptance_fixture_scenario'"
                + " AND column_name = 'policy_unapplied_count' AND data_type = 'integer'"))
                .as("结论里要有「打中了、动作没生效」的规则条数").isEqualTo(1);
    }

    // ==================== 语句与工具 ====================

    /** 事务工厂用 Spring 那一套，与默认真库用例的会话工厂保持同一种建法。 */
    private static SqlSessionFactory buildSessionFactory(DataSource source) throws Exception {
        Configuration configuration = new Configuration(
                new Environment("acceptance-tables-postgres", new SpringManagedTransactionFactory(), source));
        for (String resource : List.of("mapper/AgentRunMapper.xml", "mapper/AcceptanceReleasePointMapper.xml")) {
            try (InputStream xml = Resources.getResourceAsStream(resource)) {
                new XMLMapperBuilder(xml, configuration, resource, configuration.getSqlFragments()).parse();
            }
        }
        return new SqlSessionFactoryBuilder().build(configuration);
    }

    /** 造一条 Run：走真实插入语句，列集合与约束由映射文件保证，不手写一大串列名。 */
    private static void createRun(String runId) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setUserId("user-1");
        run.setDeploymentId("stable");
        run.setDeploymentGenerationId("gen-" + "a".repeat(64));
        run.setStatus(AgentRunStatus.EXECUTING);
        run.setCurrentStep(0);
        run.setMaxSteps(20);
        run.setPlanJson("{}");
        run.setSnapshotJson("{}");
        run.setTtlExpiresAt(OffsetDateTime.now().plusHours(1));
        run.setExt("{}");
        run.setSchedulerVersion("DUAL_POOL_V2");
        run.setPlanGeneration(0);
        run.setRunControlVersion(0L);
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            assertThat(session.getMapper(AgentRunMapper.class).insert(run)).isEqualTo(1);
        }
    }

    private static void createSchema(String schema) throws Exception {
        new Schema(open(target, null)).execute("CREATE SCHEMA " + schema);
    }

    private static void dropSchema(String schema) throws Exception {
        new Schema(open(target, null)).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    /**
     * 打开数据源：临时 schema 用数据源自己的 schema 属性指定，不往连接串后面拼参数——
     * 连接串里已经带了同名参数时，拼上去会各说一套。
     */
    private static DataSource open(Stage3WaitContractPostgresTest.Target target, String schema) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(target.jdbcUrl());
        if (schema != null) {
            dataSource.setCurrentSchema(schema);
        }
        if (target.user() != null) {
            dataSource.setUser(target.user());
        }
        if (target.password() != null) {
            dataSource.setPassword(target.password());
        }
        return dataSource;
    }

    /** 布尔开关：只认 1/true/yes（大小写不敏感），其余都当没开。 */
    private static boolean flag(String name) {
        String raw = System.getenv(name);
        if (raw == null) {
            return false;
        }
        String trimmed = raw.strip().toLowerCase(java.util.Locale.ROOT);
        return "1".equals(trimmed) || "true".equals(trimmed) || "yes".equals(trimmed);
    }

    /** 一个临时 schema 上的执行入口：语句、计数与约束反例都从同一个数据源走。 */
    private record Schema(DataSource source) {

        void execute(String sql) throws Exception {
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }

        long count(String sql) throws Exception {
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(sql)) {
                rows.next();
                return rows.getLong(1);
            }
        }

        String string(String sql) throws Exception {
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(sql)) {
                rows.next();
                return rows.getString(1);
            }
        }

        /** 插一条应当被约束拒绝的语句：报错里必须点名是那条约束，否则说明拒绝它的不是我们要证明的那条。 */
        void expectRejected(String sql, String constraintName) throws Exception {
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(sql);
            } catch (SQLException e) {
                if (constraintName != null) {
                    assertThat(e.getMessage()).as("拒绝这条语句的应当是 " + constraintName)
                            .contains(constraintName);
                }
                return;
            }
            throw new AssertionError("这条语句本该被约束拒绝，却写进去了：" + sql);
        }

        /** 整份执行一份升级脚本：与迁移执行器的做法一致，不切句。 */
        void executeScript(String name) throws Exception {
            executeWhole(MigrationStatements.read(name), name);
        }

        /** 整份执行一段脚本文本（带自己的事务范围），报错时点名是哪一份。 */
        void executeWhole(String script, String label) throws Exception {
            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(script);
            } catch (SQLException e) {
                throw new IllegalStateException("整份执行失败：" + label, e);
            }
        }

        /** 当前连接的默认 schema，用来证明写入没有被连接串参数带到别处。 */
        String currentSchema() throws Exception {
            return string("SELECT current_schema()");
        }
    }
}
