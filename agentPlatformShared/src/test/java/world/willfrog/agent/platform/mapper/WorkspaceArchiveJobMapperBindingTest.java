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

class WorkspaceArchiveJobMapperBindingTest {

    @Test
    void retryableQuerySelectsPendingAndFailed() throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(WorkspaceArchiveJobMapper.class);
        Path path = Path.of("src/main/resources/mapper/WorkspaceArchiveJobMapper.xml");
        if (!Files.exists(path)) {
            path = Path.of("agentPlatformShared/src/main/resources/mapper/WorkspaceArchiveJobMapper.xml");
        }
        new XMLMapperBuilder(new StringReader(Files.readString(path)), configuration,
                "WorkspaceArchiveJobMapper.xml", configuration.getSqlFragments()).parse();

        String prefix = WorkspaceArchiveJobMapper.class.getName() + ".";
        BoundSql retryable = configuration.getMappedStatement(prefix + "listRetryable")
                .getBoundSql(Map.of("limit", 20, "deploymentId", "beta-test", "laneTag", "lane-a"));
        assertThat(retryable.getSql()).contains("PENDING").contains("FAILED");
        assertThat(retryable.getSql()).contains("job.user_id");
        assertThat(retryable.getSql()).contains("job.status");
        assertThat(retryable.getSql()).contains("run_row.lane_tag =");
        assertThat(retryable.getSql()).doesNotContain("IS NOT DISTINCT FROM");
        assertThat(retryable.getSql()).doesNotContain("REJECTED");

        Map<String, Object> mainParams = new HashMap<>();
        mainParams.put("limit", 20);
        mainParams.put("deploymentId", "beta-test");
        mainParams.put("laneTag", null);
        BoundSql mainLane = configuration.getMappedStatement(prefix + "listRetryable")
                .getBoundSql(mainParams);
        assertThat(mainLane.getSql()).contains("run_row.lane_tag IS NULL");

        BoundSql succeeded = configuration.getMappedStatement(prefix + "hasSucceeded")
                .getBoundSql(Map.of("runId", "run-1"));
        assertThat(succeeded.getSql()).contains("SUCCEEDED");
        assertThat(succeeded.getSql()).doesNotContain("REJECTED");

        BoundSql abandon = configuration.getMappedStatement(prefix + "markAbandonedIfUnfinished")
                .getBoundSql(Map.of("runId", "run-1", "reason", "deletion-requested"));
        assertThat(abandon.getSql()).contains("ABANDONED");
        assertThat(abandon.getSql()).contains("PENDING");
        assertThat(abandon.getSql()).contains("FAILED");
        assertThat(abandon.getSql()).doesNotContain("SUCCEEDED");
    }
}
