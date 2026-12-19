package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRunFamilyMapperBindingTest {
    @Test
    void childControlAndTreeDeletionStatementsBind() throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(AgentRunMapper.class);
        Path path = Path.of("src/main/resources/mapper/AgentRunMapper.xml");
        if (!Files.exists(path)) {
            path = Path.of("agentPlatformShared/src/main/resources/mapper/AgentRunMapper.xml");
        }
        new XMLMapperBuilder(new StringReader(Files.readString(path)), configuration,
                "AgentRunMapper.xml", configuration.getSqlFragments()).parse();

        String prefix = AgentRunMapper.class.getName() + ".";
        for (String statement : new String[]{"findByIdAndUserForUpdate", "isChildRun",
                "listChildRunsByRootForUpdate", "deleteChildIntentsByRoot",
                "deleteEmptyTreeCapacityByRoot"}) {
            assertThat(configuration.hasStatement(prefix + statement)).isTrue();
        }
        Map<String, Object> params = new HashMap<>();
        params.put("userId", "u");
        params.put("limit", 20);
        params.put("offset", 0);
        BoundSql list = configuration.getMappedStatement(prefix + "listByUser").getBoundSql(params);
        BoundSql count = configuration.getMappedStatement(prefix + "countByUser").getBoundSql(params);
        assertThat(list.getSql()).contains("run_row.ext").contains("child_run");
        assertThat(count.getSql()).contains("run_row.ext").contains("child_run");

        Map<String, Object> idParams = new HashMap<>();
        idParams.put("id", "r1");
        idParams.put("userId", "u");
        BoundSql byId = configuration.getMappedStatement(prefix + "findByIdAndUser").getBoundSql(idParams);
        BoundSql byIdUpdate = configuration.getMappedStatement(prefix + "findByIdAndUserForUpdate")
                .getBoundSql(idParams);
        assertThat(byId.getSql()).contains("user_hidden_at IS NULL");
        assertThat(byIdUpdate.getSql()).contains("user_hidden_at IS NULL");

        BoundSql children = configuration.getMappedStatement(prefix + "listChildRunsByRootForUpdate")
                .getBoundSql(Map.of("rootRunId", "root"));
        assertThat(children.getSql()).contains("child.ext");

        BoundSql hide = configuration.getMappedStatement(prefix + "hideUnarchived")
                .getBoundSql(Map.of("id", "r1", "userId", "u", "reason", "workspace-not-archived"));
        assertThat(hide.getSql()).contains("deletion_started_at IS NULL");
        assertThat(hide.getSql()).doesNotContain("deletion_started_at IS NOT NULL");
        assertThat(hide.getSql()).contains("hidden_idempotency_key");
        assertThat(hide.getSql()).contains("idempotency_key = NULL");
        assertThat(hide.getSql()).contains("request_digest = NULL");
        assertThat(hide.getSql()).contains("UPDATE alphafrog_agent_run");
        assertThat(hide.getSql()).doesNotContain("alphafrog_agent_message");
        assertThat(hide.getSql()).doesNotContain("alphafrog_agent_run_event");
        assertThat(hide.getSql()).doesNotContain("alphafrog_sandbox_workspace");
        assertThat(hide.getSql()).doesNotContain("alphafrog_agent_credit");
        assertThat(configuration.hasStatement(prefix + "findHiddenByUserIdempotencyKey")).isFalse();
        assertThat(configuration.hasStatement(prefix + "resetHiddenForCreate")).isFalse();

        Map<String, Object> deploymentParams = new HashMap<>();
        deploymentParams.put("id", "r1");
        deploymentParams.put("userId", "u");
        deploymentParams.put("deploymentId", "beta-test");
        BoundSql byDeployment = configuration.getMappedStatement(prefix + "findByIdAndUserForDeployment")
                .getBoundSql(deploymentParams);
        BoundSql byIdempotency = configuration.getMappedStatement(prefix + "findByUserIdempotencyKey")
                .getBoundSql(Map.of("userId", "u", "idempotencyKey", "k"));
        assertThat(byDeployment.getSql()).contains("user_hidden_at IS NULL");
        assertThat(byIdempotency.getSql()).contains("user_hidden_at IS NULL");

        Map<String, Object> resumeParams = new HashMap<>();
        resumeParams.put("id", "r1");
        resumeParams.put("userId", "u");
        BoundSql resume = configuration.getMappedStatement(prefix + "resetForResume")
                .getBoundSql(resumeParams);
        BoundSql followUp = configuration.getMappedStatement(prefix + "admitFollowUpForDeployment")
                .getBoundSql(deploymentParams);
        assertThat(resume.getSql()).contains("user_hidden_at IS NULL");
        assertThat(followUp.getSql()).contains("user_hidden_at IS NULL");
    }
}
