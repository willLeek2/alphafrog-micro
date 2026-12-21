package world.willfrog.agent.platform.mapper;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行轨迹长期明细 Mapper 映射文件的 SQL 文本断言。
 *
 * <p>本机不连数据库，只核对映射文件结构合法、写入冲突口径、本地超时与串行化语句、
 * 调用编号核对语句，以及本 Mapper 不再保留未使用的读取与清理语句。
 * 真实数据库行为由 Beta 验证流程覆盖。</p>
 */
class AgentRunTraceDetailMapperSqlTest {

    private static final String TABLE = "alphafrog_agent_run_trace_detail";
    private static final String CONFLICT_TARGET =
            "ON CONFLICT (run_id, trace_id, content_type, chunk_no) DO NOTHING";

    private static final String XML = readXml();

    private static String readXml() {
        try (InputStream in = AgentRunTraceDetailMapperSqlTest.class.getClassLoader()
                .getResourceAsStream("mapper/AgentRunTraceDetailMapper.xml")) {
            assertThat(in).as("找不到 mapper/AgentRunTraceDetailMapper.xml").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("读取 AgentRunTraceDetailMapper.xml 失败", e);
        }
    }

    @Test
    void xmlIsWellFormedAndUsesExpectedNamespace() throws Exception {
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new java.io.ByteArrayInputStream(XML.getBytes(StandardCharsets.UTF_8)));
        assertThat(document.getDocumentElement().getAttribute("namespace"))
                .isEqualTo("world.willfrog.agent.platform.mapper.AgentRunTraceDetailMapper");
    }

    @Test
    void insertStatementsUseOnConflictDoNothingOnChunkIdentity() {
        assertThat(XML)
                .contains("INSERT INTO " + TABLE)
                .contains(CONFLICT_TARGET);
        assertThat(XML.split("ON CONFLICT \\(run_id, trace_id, content_type, chunk_no\\) DO NOTHING", -1))
                .as("仅保留实际使用的批量幂等写入语句")
                .hasSize(2);
        assertThat(XML)
                .as("批量写入按 items 展开")
                .contains("<foreach collection=\"items\"");
        assertThat(XML)
                .as("生产代码不调用的单条写入语句已删除")
                .doesNotContain("<insert id=\"insertIgnore\"");
    }

    @Test
    void callSeqCheckStatementUsesRunIdAndCallSeq() {
        assertThat(XML)
                .as("按运行内调用序号核对重号")
                .contains("<select id=\"countByRunIdAndCallSeq\" resultType=\"int\">")
                .contains("WHERE run_id = #{runId}")
                .contains("AND call_seq = #{callSeq}");
    }

    @Test
    void runWriteSerializationAndTracePresenceStatementsUseExpectedSql() {
        assertThat(XML)
                .as("写入事务开头设置仅当前事务有效的本地锁等待与语句超时")
                .contains("<select id=\"setLocalLockTimeout\" resultType=\"int\">")
                .contains("set_config('lock_timeout', '5s', true)")
                .contains("set_config('statement_timeout', '30s', true)")
                .as("事务级咨询锁按运行锁键加锁，且用 SELECT 1 包裹 void 返回函数")
                .contains("<select id=\"acquireRunWriteLock\" resultType=\"int\">")
                .contains("pg_advisory_xact_lock(#{lockKey})")
                .contains("SELECT 1")
                .as("同一运行内按 (run_id, trace_id) 判断是否已有行")
                .contains("<select id=\"countByRunIdAndTraceId\" resultType=\"int\">")
                .contains("WHERE run_id = #{runId}")
                .contains("AND trace_id = #{traceId}");
    }

    @Test
    void unusedReadAndCleanupStatementsAreRemoved() {
        assertThat(XML)
                .as("生产代码从不调用的读取与清理语句已删除，清理改由清理任务自身 SQL 负责")
                .doesNotContain("<select id=\"listByRunId\"")
                .doesNotContain("id=\"listByRunIdAfter\"")
                .doesNotContain("id=\"listDueIds\"")
                .doesNotContain("id=\"deleteByIds\"")
                .doesNotContain("id=\"deleteDueBatch\"")
                .doesNotContain("id=\"countDue\"")
                .doesNotContain("<delete")
                .doesNotContain("ORDER BY call_seq")
                .doesNotContain("alphafrog_agent_run_event")
                .doesNotContain("alphafrog_agent_run ");
    }
}
