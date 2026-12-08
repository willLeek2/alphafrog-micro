package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 解析真实 MyBatis 映射，核对 executeQuery 的会话在途统计与重放续占只读写任务行。
 *
 * <p>运行表的锚点列随迁移 031 删除，这两条语句的判据必须落在
 * {@code alphafrog_agent_async_tool_task} 与等待组上；任何一处再引用锚点列，都会在 031 之后
 * 变成运行期 SQL 错误。</p>
 */
class WaitGroupMapperQueryReplayBindingTest {

    private static final String NAMESPACE = WaitGroupMapper.class.getName();

    @Test
    void replayRenewalOnlyRefreshesTheMatchingTaskRow() throws Exception {
        Configuration configuration = parseMapper();

        var statement = configuration.getMappedStatement(NAMESPACE + ".renewExecuteQueryReplayClaim");
        assertThat(statement.getSqlCommandType()).isEqualTo(SqlCommandType.UPDATE);

        Map<String, Object> params = Map.of(
                "runId", "run-1", "groupId", 7L, "memberIdentity", "member-1",
                "toolName", "executeQuery",
                "operationId", "op-1", "requestFingerprint", "fp-1",
                "createRequestJson", "{\"code\":\"print(1)\"}",
                "planGeneration", 2L, "runControlVersion", 5L);
        var bound = statement.getBoundSql(params);

        var method = Arrays.stream(WaitGroupMapper.class.getMethods())
                .filter(candidate -> candidate.getName().equals("renewExecuteQueryReplayClaim"))
                .findFirst().orElseThrow();
        Set<String> javaNames = Arrays.stream(method.getParameters())
                .map(parameter -> parameter.getAnnotation(org.apache.ibatis.annotations.Param.class).value())
                .collect(Collectors.toSet());
        assertThat(bound.getParameterMappings().stream()
                .map(mapping -> mapping.getProperty()).collect(Collectors.toSet()))
                .isEqualTo(javaNames);

        String sql = normalize(bound.getSql());
        assertThat(sql)
                .startsWith("UPDATE alphafrog_agent_async_tool_task t SET updated_at = clock_timestamp()")
                .contains("t.run_id = ?", "t.group_id = ?", "t.member_identity = ?", "t.tool_name = ?")
                .contains("t.state IN ('PENDING', 'RUNNING')", "t.task_id IS NULL")
                .contains("t.external_operation_id = ?", "t.request_json ->> 'operationId' = ?")
                .contains("t.request_json ->> 'requestFingerprint' = ?")
                .contains("t.request_json ->> 'workspaceRefusalCode' IS NULL")
                .contains("'createRequestExpired'")
                .contains("r.status = 'EXECUTING'", "r.plan_generation = ?", "r.run_control_version = ?")
                .contains("g.state = 'WAITING'", "g.plan_generation = ?")
                .doesNotContain("tool_job_anchor_json", "SET dispatch_proof_json");
    }

    @Test
    void inFlightCountReadsTaskRowsAndExcludesTheCurrentOperation() throws Exception {
        Configuration configuration = parseMapper();

        var statement = configuration.getMappedStatement(NAMESPACE + ".countInFlightExecuteQueryByUser");
        Map<String, Object> params = Map.of("userId", "user-1", "toolName", "executeQuery",
                "operationId", "op-1", "staleSeconds", 600);
        var bound = statement.getBoundSql(params);
        String sql = normalize(bound.getSql());

        assertThat(sql)
                .startsWith("SELECT COUNT(*)")
                .contains("FROM alphafrog_agent_async_tool_task t")
                .contains("r.user_id = ?")
                .contains("r.status NOT IN ('COMPLETED', 'PARTIAL', 'FAILED', 'CANCELED', 'EXPIRED')")
                .contains("t.tool_name = ?")
                .doesNotContain("'executeQuery'")
                .contains("t.state IN ('PENDING', 'RUNNING')")
                .contains("(t.request_json <> '{}'::jsonb OR t.task_id IS NOT NULL)")
                .contains("t.external_operation_id <> ?")
                .contains("t.updated_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 second')")
                .doesNotContain("tool_job_anchor_json");

        assertThat(bound.getParameterMappings().stream()
                .map(mapping -> mapping.getProperty()).collect(Collectors.toList()))
                .containsExactly("userId", "toolName", "operationId", "staleSeconds");
    }

    private Configuration parseMapper() throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(WaitGroupMapper.class);
        String resource = "mapper/WaitGroupMapper.xml";
        try (var input = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource,
                    configuration.getSqlFragments()).parse();
        }
        return configuration;
    }

    private static String normalize(String sql) {
        return sql.replaceAll("\\s+", " ").trim();
    }
}
