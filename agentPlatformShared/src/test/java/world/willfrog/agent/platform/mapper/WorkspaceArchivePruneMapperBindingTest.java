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

class WorkspaceArchivePruneMapperBindingTest {

    @Test
    void retryableQuerySelectsPendingOnly() throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(WorkspaceArchivePruneMapper.class);
        Path path = Path.of("src/main/resources/mapper/WorkspaceArchivePruneMapper.xml");
        if (!Files.exists(path)) {
            path = Path.of("agentPlatformShared/src/main/resources/mapper/WorkspaceArchivePruneMapper.xml");
        }
        new XMLMapperBuilder(new StringReader(Files.readString(path)), configuration,
                "WorkspaceArchivePruneMapper.xml", configuration.getSqlFragments()).parse();

        String prefix = WorkspaceArchivePruneMapper.class.getName() + ".";
        BoundSql retryable = configuration.getMappedStatement(prefix + "listRetryable")
                .getBoundSql(Map.of("limit", 20, "laneTag", "lane-a"));
        assertThat(retryable.getSql()).contains("PENDING");
        assertThat(retryable.getSql()).contains("lane_tag =");
        assertThat(retryable.getSql()).doesNotContain("IS NOT DISTINCT FROM");
        assertThat(retryable.getSql()).doesNotContain("SUCCEEDED");

        Map<String, Object> mainParams = new HashMap<>();
        mainParams.put("limit", 20);
        mainParams.put("laneTag", null);
        BoundSql mainLane = configuration.getMappedStatement(prefix + "listRetryable")
                .getBoundSql(mainParams);
        assertThat(mainLane.getSql()).contains("lane_tag IS NULL");

        BoundSql upsert = configuration.getMappedStatement(prefix + "upsertPending")
                .getBoundSql(Map.of(
                        "pruneId", "11111111-1111-1111-1111-111111111111",
                        "versionId", "22222222-2222-2222-2222-222222222222",
                        "workspaceId", "ws",
                        "logicalWorkspaceId", "logical",
                        "objectKey", "alphafrog-sandbox-v1/a.tgz",
                        "runId", "run-1",
                        "laneTag", "v17-p02-archive"));
        assertThat(upsert.getSql()).contains("ON CONFLICT");
        assertThat(upsert.getSql()).contains("SUCCEEDED");
    }
}
