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
 * <p>本机不连数据库，只核对映射文件结构合法、写入冲突口径、查询排序、到期分批与计数语句，
 * 以及只操作长期明细表本身。真实数据库行为由 Beta 验证流程覆盖。</p>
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
    void xmlIsWellFormedAndUsesExpectedNamespaceAndResultMap() throws Exception {
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new java.io.ByteArrayInputStream(XML.getBytes(StandardCharsets.UTF_8)));
        assertThat(document.getDocumentElement().getAttribute("namespace"))
                .isEqualTo("world.willfrog.agent.platform.mapper.AgentRunTraceDetailMapper");
        assertThat(XML)
                .contains("type=\"world.willfrog.agent.platform.entity.AgentRunTraceDetail\"")
                .contains("<result property=\"contentTruncated\" column=\"content_truncated\"/>")
                .contains("<result property=\"occurredAt\" column=\"occurred_at\"/>")
                .contains("<result property=\"expiresAt\" column=\"expires_at\"/>");
    }

    @Test
    void insertStatementsUseOnConflictDoNothingOnChunkIdentity() {
        assertThat(XML)
                .contains("INSERT INTO " + TABLE)
                .contains(CONFLICT_TARGET);
        assertThat(XML.split("ON CONFLICT \\(run_id, trace_id, content_type, chunk_no\\) DO NOTHING", -1))
                .as("单条写入与批量写入都必须使用同一冲突忽略语义")
                .hasSize(3);
        assertThat(XML)
                .as("批量写入按 items 展开")
                .contains("<foreach collection=\"items\"");
    }

    @Test
    void runQueriesOrderByCallSeqAndId() {
        assertThat(XML)
                .contains("WHERE run_id = #{runId}")
                .contains("ORDER BY call_seq ASC, id ASC")
                .contains("LIMIT #{limit}");
        assertThat(XML).as("按运行内调用序号核对重号")
                .contains("countByRunIdAndCallSeq")
                .contains("WHERE run_id = #{runId}")
                .contains("AND call_seq = #{callSeq}");
    }

    @Test
    void runWriteSerializationAndTracePresenceStatementsUseExpectedSql() {
        assertThat(XML)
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
    void dueBatchDeleteAndRemainingCountUseExpiresIndexColumns() {
        assertThat(XML)
                .contains("WHERE expires_at &lt; CURRENT_TIMESTAMP")
                .contains("ORDER BY expires_at ASC, id ASC")
                .contains("LIMIT #{limit}");
        assertThat(XML).as("按主键集合删除")
                .contains("<foreach collection=\"ids\"");
        assertThat(XML).as("剩余到期行数统计")
                .contains("SELECT COUNT(*)");
        assertThat(XML).as("清理用批次删除只删本表")
                .contains("DELETE FROM " + TABLE)
                .doesNotContain("alphafrog_agent_run_event")
                .doesNotContain("alphafrog_agent_run ");
    }
}
