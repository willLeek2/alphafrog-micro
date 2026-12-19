package world.willfrog.agent.platform.mapper;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行轨迹长期明细表迁移的关键结构：建表写操作幂等、字段与唯一约束齐全、清理索引存在、不设外键。
 *
 * <p>本机不连数据库，只做脚本文本断言；真库执行与回滚核验由运维在 Beta / 生产按流程留证。</p>
 */
class AgentRunTraceDetailMigrationSqlTest {

    private static final String UPGRADE_SCRIPT = "010_agent_run_trace_detail.sql";
    private static final String ROLLBACK_RELATIVE =
            "migrate/rollbacks/v1.7/010_agent_run_trace_detail_down.sql";
    private static final String TABLE = "alphafrog_agent_run_trace_detail";

    private static final String UPGRADE = MigrationStatements.read(UPGRADE_SCRIPT);

    @Test
    void upgradeCreatesTableAndIndexesIdempotently() {
        assertThat(UPGRADE).as("建表必须可重复执行")
                .contains("CREATE TABLE IF NOT EXISTS " + TABLE);
        assertThat(UPGRADE).as("按运行顺序读取的普通索引必须可重复执行")
                .contains("CREATE INDEX IF NOT EXISTS idx_agent_run_trace_detail_run_seq");
        assertThat(UPGRADE).as("按到期时间清理的普通索引必须可重复执行")
                .contains("CREATE INDEX IF NOT EXISTS idx_agent_run_trace_detail_expires");
        List<String> statements = MigrationStatements.split(UPGRADE);
        assertThat(statements).as("切句后每条都能交给执行器")
                .isNotEmpty()
                .allSatisfy(statement -> assertThat(statement).isNotBlank());
        assertThat(statements.get(0)).contains("CREATE TABLE IF NOT EXISTS " + TABLE);
        assertThat(statements.stream().filter(s -> s.startsWith("CREATE TABLE") || s.startsWith("CREATE INDEX"))
                .toList())
                .as("每条建表与建索引语句都带 IF NOT EXISTS")
                .isNotEmpty()
                .allSatisfy(statement -> assertThat(statement).contains("IF NOT EXISTS"));
    }

    @Test
    void upgradeDefinesExpectedColumnsAndChecks() {
        assertThat(UPGRADE)
                .contains("id BIGSERIAL PRIMARY KEY")
                .contains("run_id VARCHAR(64) NOT NULL")
                .contains("call_seq BIGINT NOT NULL")
                .contains("trace_id VARCHAR(256) NOT NULL")
                .contains("content_type VARCHAR(32) NOT NULL")
                .contains("chunk_no INTEGER NOT NULL DEFAULT 0")
                .contains("chunk_total INTEGER NOT NULL DEFAULT 1")
                .contains("content TEXT NOT NULL")
                .contains("content_truncated BOOLEAN NOT NULL DEFAULT FALSE")
                .contains("occurred_at TIMESTAMPTZ NOT NULL")
                .contains("expires_at TIMESTAMPTZ NOT NULL")
                .contains("created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP");
        assertThat(UPGRADE).as("六个内容类型英文短码的 CHECK")
                .contains("CHECK (content_type IN "
                        + "('PROMPT','REASONING','MODEL_OUTPUT','TOOL_PARAMS','TOOL_OUTPUT','RAW_HTTP'))");
        assertThat(UPGRADE)
                .contains("CHECK (chunk_no >= 0)")
                .contains("CHECK (chunk_total >= 1)")
                .contains("CHECK (chunk_no < chunk_total)");
    }

    @Test
    void upgradeUsesChunkUniqueKeyAndTwoPlainIndexes() {
        assertThat(UPGRADE)
                .contains("CONSTRAINT uq_agent_run_trace_detail_chunk "
                        + "UNIQUE (run_id, trace_id, content_type, chunk_no)");
        assertThat(UPGRADE)
                .contains("ON " + TABLE + " (run_id, call_seq, id)")
                .contains("ON " + TABLE + " (expires_at, id)");
        assertThat(UPGRADE).as("运行顺序索引与到期索引都不是唯一索引")
                .doesNotContain("CREATE UNIQUE INDEX");
    }

    @Test
    void upgradeHasNoForeignKeyOrCascade() {
        String upper = UPGRADE.toUpperCase();
        assertThat(upper).as("不设外键，运行删除后明细保留到到期")
                .doesNotContain("REFERENCES")
                .doesNotContain("FOREIGN KEY")
                .doesNotContain("ON DELETE CASCADE");
    }

    @Test
    void upgradeCommentsTableAndColumnsInChinese() {
        assertThat(UPGRADE).contains("COMMENT ON TABLE " + TABLE + " IS");
        for (String column : List.of("id", "run_id", "call_seq", "trace_id", "content_type",
                "chunk_no", "chunk_total", "content", "content_truncated",
                "occurred_at", "expires_at", "created_at")) {
            assertThat(UPGRADE).as("列 " + column + " 要有中文注释")
                    .contains("COMMENT ON COLUMN " + TABLE + "." + column + " IS");
        }
    }

    @Test
    void upgradeLeavesTransactionControlToTheMigrationExecutor() {
        assertThat(UPGRADE).as("脚本自己提交会把表结构与台账行拆开，中途退出后无法重跑")
                .doesNotContain("BEGIN;")
                .doesNotContain("COMMIT;")
                .doesNotContain("ROLLBACK;")
                .doesNotContain("\\");
    }

    @Test
    void scriptsDoNotHardcodeOwnerOrAccount() {
        for (String text : List.of(UPGRADE, rollbackScript())) {
            String upper = text.toUpperCase();
            assertThat(upper).doesNotContain("OWNER TO").doesNotContain("GRANT ").doesNotContain("SET ROLE");
            assertThat(text).doesNotContain("alphafrogbeta")
                    .doesNotContain("af_observe_ro")
                    .doesNotContain("afobserve_ro");
        }
    }

    @Test
    void rollbackDropsTableInsideExplicitTransaction() {
        String rollback = rollbackScript();
        assertThat(rollback).as("回退脚本头要写明 psql 用法")
                .contains("psql -v ON_ERROR_STOP=1 -f 010_agent_run_trace_detail_down.sql");
        int begin = rollback.indexOf("BEGIN;");
        int drop = rollback.indexOf("DROP TABLE IF EXISTS " + TABLE + ";");
        int commit = rollback.indexOf("COMMIT;");
        assertThat(begin).isNotNegative();
        assertThat(drop).isGreaterThan(begin);
        assertThat(commit).isGreaterThan(drop);
    }

    private static String rollbackScript() {
        Path userDir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (Path base = userDir; base != null; base = base.getParent()) {
            Path candidate = base.resolve(ROLLBACK_RELATIVE);
            if (Files.isRegularFile(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取回退脚本失败：" + candidate, e);
                }
            }
        }
        throw new IllegalStateException("在 " + userDir + " 的各级父目录下都没有 " + ROLLBACK_RELATIVE);
    }
}
