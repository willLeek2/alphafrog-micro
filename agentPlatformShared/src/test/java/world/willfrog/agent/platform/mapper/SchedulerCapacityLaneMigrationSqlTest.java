package world.willfrog.agent.platform.mapper;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 此前改造调度容量泳道迁移与回退脚本的关键约束。
 *
 * <p>升级脚本由迁移执行器整份交给一次 {@code cur.execute} 并在同一个事务里写台账行，
 * 脚本自己写事务控制语句会把表结构改动与台账行拆成两个事务，进程若在中间退出就无法重跑；
 * 回退脚本由操作者用 psql 显式执行，保留自己的事务范围。两条都要有自动断言，不能靠人看。</p>
 */
class SchedulerCapacityLaneMigrationSqlTest {

    private static final String UPGRADE = MigrationStatements.read(
            "030_agent_run_scheduler_capacity_lane.sql");
    private static final String DOWNGRADE = readDowngrade();

    private static String readDowngrade() {
        Path upgrade = MigrationStatements.locate("030_agent_run_scheduler_capacity_lane.sql");
        Path downgrade = upgrade.getParent().getParent().getParent().getParent()
                .resolve("rollbacks/v1.5/030_agent_run_scheduler_capacity_lane_down.sql");
        return MigrationStatements.read(downgrade);
    }

    @Test
    void upgradeWidensBothScopeKeysAndAddsTheFlipFlag() {
        // 表名与它自己的 ALTER 语句在同一段脚本文本里配对断言：脚本只改一张表时这里会失败。
        assertThat(UPGRADE).as("容量表的作用域键要放宽到 128")
                .containsPattern("(?s)ALTER TABLE alphafrog_agent_scheduler_capacity_state\\s+"
                        + "ALTER COLUMN scope_key TYPE VARCHAR\\(128\\);");
        assertThat(UPGRADE).as("轮次表的作用域键也要放宽到 128，不能只改一张表")
                .containsPattern("(?s)ALTER TABLE alphafrog_agent_scheduler_round\\s+"
                        + "ALTER COLUMN scope_key TYPE VARCHAR\\(128\\);");
        assertThat(UPGRADE).as("容量表要有本次判定是否翻转的日志列")
                .containsPattern("(?s)ALTER TABLE alphafrog_agent_scheduler_capacity_state\\s+"
                        + "ADD COLUMN last_flip BOOLEAN NOT NULL DEFAULT FALSE;");
    }

    @Test
    void upgradeLeavesTransactionControlToTheMigrationExecutor() {
        assertThat(UPGRADE).as("脚本自己提交会把表结构与台账行拆开，重跑时报列已存在")
                .doesNotContain("BEGIN;")
                .doesNotContain("COMMIT;");
    }

    @Test
    void downgradeNarrowsTheKeysAndRemovesTheFlipFlag() {
        assertThat(DOWNGRADE).as("回退要删掉容量表上本步增加的列")
                .containsPattern("(?s)ALTER TABLE alphafrog_agent_scheduler_capacity_state\\s+"
                        + "DROP COLUMN IF EXISTS last_flip;");
        assertThat(DOWNGRADE).as("容量表要收窄回 32 字符")
                .containsPattern("(?s)ALTER TABLE alphafrog_agent_scheduler_capacity_state\\s+"
                        + "ALTER COLUMN scope_key TYPE VARCHAR\\(32\\);");
        assertThat(DOWNGRADE).as("轮次表也要收窄回 32 字符，不能只改一张表")
                .containsPattern("(?s)ALTER TABLE alphafrog_agent_scheduler_round\\s+"
                        + "ALTER COLUMN scope_key TYPE VARCHAR\\(32\\);");
        assertThat(DOWNGRADE).as("存在泳道行或超长键时直接报错，不静默截断")
                .contains("RAISE EXCEPTION")
                .containsPattern("(?s)FROM alphafrog_agent_scheduler_round.*?length\\(scope_key\\) > 32");
        assertThat(DOWNGRADE).as("升级时加的列注释也要清掉")
                .contains("COMMENT ON COLUMN alphafrog_agent_scheduler_capacity_state.scope_key IS NULL");
    }

    @Test
    void downgradeKeepsItsOwnTransactionBoundaryForTheOperator() {
        assertThat(DOWNGRADE).as("回退脚本由操作者用 psql 显式执行，保留自己的事务范围")
                .contains("BEGIN;")
                .contains("COMMIT;")
                .contains("必须由操作者显式执行");
    }
}
