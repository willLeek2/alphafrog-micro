package world.willfrog.agent.platform.mapper;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 成本与单价 Mapper 映射文件的 SQL 文本断言。本机不连数据库。
 */
class AgentRunLlmCallCostMapperSqlTest {

    private static final String COST_XML = readXml("mapper/AgentRunLlmCallCostMapper.xml");
    private static final String PRICE_XML = readXml("mapper/AgentModelPriceMapper.xml");
    private static final String ARCHIVE_XML = readXml("mapper/AgentRunLlmCallCostArchiveMapper.xml");

    @Test
    void costMapperHasInsertAndSelectWithoutUpdateOrDelete() throws Exception {
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new java.io.ByteArrayInputStream(COST_XML.getBytes(StandardCharsets.UTF_8)));
        assertThat(document.getDocumentElement().getAttribute("namespace"))
                .isEqualTo("world.willfrog.agent.platform.mapper.AgentRunLlmCallCostMapper");
        assertThat(COST_XML)
                .contains("INSERT INTO alphafrog_agent_run_llm_call_cost")
                .contains("<select id=\"selectByRunIdAndTraceId\"")
                .contains("<select id=\"selectByRecordId\"")
                .contains("WHERE run_id = #{runId}")
                .contains("AND trace_id = #{traceId}")
                .doesNotContain("<update")
                .doesNotContain("<delete");
    }

    @Test
    void priceMapperLocksByModelNameAndChecksSelectedEffectiveFrom() {
        assertThat(PRICE_XML)
                .contains("INSERT INTO alphafrog_agent_model_price")
                .contains("<select id=\"lockByModelName\"")
                .contains("FOR UPDATE")
                .contains("<select id=\"selectLatestEffectiveFrom\"")
                .contains("effective_from &lt;= #{calledAt}")
                .contains("<select id=\"selectByModelAndEffectiveFrom\"")
                .contains("AND effective_from = #{effectiveFrom}")
                .doesNotContain("<update")
                .doesNotContain("<delete");
    }

    @Test
    void archiveMapperInsertsOnConflictDoNothing() {
        assertThat(ARCHIVE_XML)
                .contains("INSERT INTO alphafrog_agent_run_llm_call_cost_archive")
                .contains("ON CONFLICT (record_id) DO NOTHING")
                .contains("<select id=\"selectByRecordId\"")
                .doesNotContain("<update")
                .doesNotContain("<delete");
    }

    private static String readXml(String classpath) {
        try (InputStream in = AgentRunLlmCallCostMapperSqlTest.class.getClassLoader()
                .getResourceAsStream(classpath)) {
            assertThat(in).as("找不到 " + classpath).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + classpath + " 失败", e);
        }
    }
}
