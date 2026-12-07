package world.willfrog.agent.platform.mapper;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本次改造测试控制表清理迁移与下行重建脚本的关键约束。
 *
 * <p>升级脚本由迁移执行器整份交给一次 {@code cur.execute} 并在同一个事务里写台账行，
 * 脚本自己写事务控制语句会把表结构改动与台账行拆成两个事务；下行脚本由操作者用 psql 显式执行，
 * 保留自己的事务范围。两条都要有自动断言，不能靠人看。</p>
 */
class AcceptanceTablesCleanupMigrationSqlTest {

    private static final String UPGRADE = MigrationStatements.read(Stage3MigrationPlan.TEST_CONTROL_TABLES_CLEANUP_SCRIPT);
    private static final String DOWNGRADE = Stage3MigrationPlan.step7TestTablesDowngradeScript();

    private static final String DROP_PREFIX = "DROP TABLE IF EXISTS ";
    private static final Pattern CREATE_TABLE = Pattern.compile("CREATE TABLE (\\w+) \\(");

    @Test
    void upgradeDropsExactlyTheSevenTestControlTables() {
        List<String> statements = MigrationStatements.split(UPGRADE);
        assertThat(statements).as("只做删除，一张表一句").hasSize(7);
        assertThat(statements).as("除这 7 张表外不删别的")
                .allSatisfy(statement -> assertThat(statement).startsWith(DROP_PREFIX));
        assertThat(statements.stream().map(statement -> statement.substring(DROP_PREFIX.length())).toList())
                .as("005 至 017 建的 7 张测试控制表都要删，别的表不碰")
                .containsExactlyInAnyOrder(
                        "alphafrog_agent_tool_job_fault_injection",
                        "alphafrog_agent_run_acceptance_fixture",
                        "alphafrog_agent_run_release_point",
                        "alphafrog_agent_run_acceptance_fixture_call",
                        "alphafrog_agent_run_acceptance_fixture_scenario",
                        "alphafrog_agent_run_acceptance_fixture_policy",
                        "alphafrog_agent_run_acceptance_fixture_rule_hit");
    }

    @Test
    void upgradeLeavesTransactionControlToTheMigrationExecutor() {
        assertThat(UPGRADE).as("脚本自己提交会让删表与台账行分属两个事务，中途退出后无法重跑")
                .doesNotContain("BEGIN;")
                .doesNotContain("COMMIT;");
    }

    @Test
    void downgradeRebuildsEveryTableTheUpgradeDrops() {
        Set<String> dropped = MigrationStatements.split(UPGRADE).stream()
                .map(statement -> statement.substring(DROP_PREFIX.length()))
                .collect(Collectors.toSet());
        Matcher matcher = CREATE_TABLE.matcher(DOWNGRADE);
        Set<String> rebuilt = new java.util.HashSet<>();
        while (matcher.find()) {
            rebuilt.add(matcher.group(1));
        }
        assertThat(rebuilt).as("升级删几张，下行就重建几张，不能多也不能少").isEqualTo(dropped);
        assertThat(MigrationStatements.split(DOWNGRADE))
                .as("某张表还在就说明 032 没有执行完，建表要直接报错，不悄悄跳过")
                .allSatisfy(statement -> assertThat(statement).doesNotContain("IF NOT EXISTS"));
    }

    @Test
    void downgradeRestoresTheColumnsAndIndexesLaterScriptsAdded() {
        assertThat(DOWNGRADE)
                .as("006 给故障注入表补的泳道标签列要还原，且仍然非空")
                .contains("    traffic_scope_id VARCHAR(96) NOT NULL,");
        assertThat(DOWNGRADE)
                .as("006 建的控制身份索引要按原来的五列还原")
                .containsPattern("(?s)CREATE INDEX idx_agent_tool_job_fault_control_identity\\s+"
                        + "ON alphafrog_agent_tool_job_fault_injection\\(\\s*"
                        + "lane_id, traffic_scope_id, deployment_version, run_id, scenario_id\\);");
        assertThat(DOWNGRADE)
                .as("005 建的待处理索引也要还原")
                .contains("CREATE INDEX idx_agent_tool_job_fault_pending");
        assertThat(DOWNGRADE)
                .as("017 给场景结论表补的 5 个 policy_* 列要还原")
                .contains("    policy_rule_count INT,\n"
                        + "    policy_hit_rule_count INT,\n"
                        + "    policy_missing_count INT,\n"
                        + "    policy_unapplied_count INT,\n"
                        + "    policy_detail TEXT,");
        for (String constraint : List.of(
                "alphafrog_agent_tool_job_fault_identity_key",
                "alphafrog_agent_run_acceptance_fixture_identity_key",
                "alphafrog_agent_run_release_point_identity_key",
                "alphafrog_agent_run_acceptance_fixture_call_identity_key",
                "alphafrog_agent_run_acceptance_fixture_call_turn_key",
                "alphafrog_agent_run_acceptance_fixture_scenario_run_key",
                "alphafrog_agent_run_acceptance_fixture_policy_run_key",
                "alphafrog_agent_run_acceptance_fixture_rule_hit_key")) {
            assertThat(DOWNGRADE).as("身份唯一约束要按原名还原：" + constraint)
                    .contains("CONSTRAINT " + constraint);
        }
    }

    @Test
    void downgradeKeepsItsOwnTransactionBoundaryForTheOperator() {
        assertThat(DOWNGRADE).as("下行脚本由操作者用 psql 显式执行，保留自己的事务范围")
                .contains("BEGIN;")
                .contains("COMMIT;")
                .contains("必须由操作者显式执行")
                .contains("psql -v ON_ERROR_STOP=1 -f");
    }
}
