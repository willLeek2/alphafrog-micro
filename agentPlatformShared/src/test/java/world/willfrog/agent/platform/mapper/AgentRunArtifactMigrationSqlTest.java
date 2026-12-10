package world.willfrog.agent.platform.mapper;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 收割产物表迁移的关键约束：建表幂等、身份唯一、相对路径列存在。
 */
class AgentRunArtifactMigrationSqlTest {

    private static final String UPGRADE = MigrationStatements.read(
            Stage3MigrationPlan.RUN_ARTIFACT_SCRIPT);

    @Test
    void upgradeCreatesTheRunArtifactTableIdempotently() {
        assertThat(UPGRADE).as("建表必须可重复执行")
                .contains("CREATE TABLE IF NOT EXISTS alphafrog_agent_run_artifact");
        assertThat(UPGRADE).as("索引也必须可重复执行")
                .contains("CREATE INDEX IF NOT EXISTS idx_agent_run_artifact_run");
        List<String> statements = MigrationStatements.split(UPGRADE);
        assertThat(statements).as("切句后每条都能交给执行器")
                .isNotEmpty()
                .allSatisfy(statement -> assertThat(statement).isNotBlank());
        assertThat(statements.get(0))
                .contains("CREATE TABLE IF NOT EXISTS alphafrog_agent_run_artifact");
    }

    @Test
    void upgradeUsesIdentityUniqueKeyAndListedColumns() {
        assertThat(UPGRADE).as("幂等身份是 (run_id, task_id, filename)")
                .contains("UNIQUE (run_id, task_id, filename)");
        assertThat(UPGRADE)
                .contains("run_id VARCHAR(64) NOT NULL")
                .contains("user_id VARCHAR(64) NOT NULL")
                .contains("task_id VARCHAR(256) NOT NULL")
                .contains("tool_call_id VARCHAR(256)")
                .contains("artifact_type VARCHAR(32) NOT NULL DEFAULT 'run_output'")
                .contains("filename VARCHAR(256) NOT NULL")
                .contains("relative_path VARCHAR(1024) NOT NULL")
                .contains("content_type VARCHAR(128) NOT NULL")
                .contains("size_bytes BIGINT NOT NULL")
                .contains("checksum VARCHAR(64) NOT NULL")
                .contains("source VARCHAR(64) NOT NULL")
                .contains("produced_at TIMESTAMPTZ NOT NULL");
        assertThat(UPGRADE).as("首版类型一律 run_output")
                .contains("CHECK (artifact_type = 'run_output')");
    }

    @Test
    void upgradeLeavesTransactionControlToTheMigrationExecutor() {
        assertThat(UPGRADE).as("脚本自己提交会把表结构与台账行拆开，中途退出后无法重跑")
                .doesNotContain("BEGIN;")
                .doesNotContain("COMMIT;");
    }

    @Test
    void rerunningTheScriptKeepsIfNotExistsGuards() {
        String secondPass = UPGRADE;
        assertThat(secondPass).contains("IF NOT EXISTS");
        assertThat(MigrationStatements.split(secondPass))
                .as("重跑时每条语句仍带 IF NOT EXISTS 或等价幂等写法")
                .allSatisfy(statement -> {
                    if (statement.startsWith("CREATE TABLE") || statement.startsWith("CREATE INDEX")) {
                        assertThat(statement).contains("IF NOT EXISTS");
                    }
                });
    }
}
