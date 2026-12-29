package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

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

    @Test
    void costMapperHasRootTreeCountAndCostAggregateQueries() {
        assertThat(COST_XML)
                .contains("<select id=\"countByRunTree\" resultType=\"long\">")
                .contains("<select id=\"sumCostByRunTree\" resultMap=\"AgentRunLlmCallCostTreeAggregateResultMap\">")
                .contains("COALESCE(SUM(input_tokens), 0) AS input_tokens")
                .contains("COALESCE(SUM(output_tokens), 0) AS output_tokens")
                .contains("COALESCE(SUM(cached_tokens), 0) AS cached_tokens")
                .contains("COALESCE(SUM(COALESCE(cost_amount, 0)), 0) AS cost_amount")
                .contains("COALESCE(SUM(COALESCE(provider_actual_cost, 0)), 0) AS provider_actual_cost")
                .contains("COALESCE(SUM(COALESCE(provider_cache_discount, 0)), 0) AS provider_cache_discount")
                .contains("COUNT(*) AS turns")
                .contains("COUNT(*) FILTER (WHERE billing_status &lt;&gt; 'OK') AS abnormal_billing_count")
                .contains("COUNT(*) FILTER (WHERE billing_status IN ('PROVIDER_ERROR', 'TIMEOUT')) AS llm_call_failure_count")
                .contains("run_id = #{rootRunId}")
                .contains("SELECT child_run_id FROM alphafrog_agent_run_child_intent WHERE root_run_id = #{rootRunId}");
    }

    @Test
    void costMapperAggregateStatementsResolveAndBindRootRunId() throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(AgentRunLlmCallCostMapper.class);
        try (InputStream input = Resources.getResourceAsStream("mapper/AgentRunLlmCallCostMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/AgentRunLlmCallCostMapper.xml",
                    configuration.getSqlFragments()).parse();
        }
        for (String statement : new String[]{"countByRunTree", "sumCostByRunTree"}) {
            var bound = configuration.getMappedStatement(
                    AgentRunLlmCallCostMapper.class.getName() + "." + statement)
                    .getBoundSql(Map.of("rootRunId", "run-root"));
            assertThat(bound.getSql())
                    .contains("alphafrog_agent_run_llm_call_cost")
                    .contains("alphafrog_agent_run_child_intent")
                    .contains("root_run_id = ?");
            assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                    .containsOnly("rootRunId");
        }
    }

    @Test
    void eventMapperCountsToolFailuresAcrossRootTree() {
        String eventXml = readXml("mapper/AgentRunEventMapper.xml");
        assertThat(eventXml)
                .contains("<select id=\"countToolFailuresByRunIds\" resultType=\"int\">")
                .contains("event_type = 'TOOL_CALL_FINISHED'")
                .contains("payload_json ->> 'success' = 'false'")
                .contains("run_id = #{rootRunId}")
                .contains("SELECT child_run_id FROM alphafrog_agent_run_child_intent WHERE root_run_id = #{rootRunId}");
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
