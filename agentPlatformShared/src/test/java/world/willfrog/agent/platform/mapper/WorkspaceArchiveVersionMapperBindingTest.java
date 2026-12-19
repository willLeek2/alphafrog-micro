package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceArchiveVersionMapperBindingTest {

    @Test
    void restoreQueryIgnoresExpiredRowsAndListFiltersUser() throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(WorkspaceArchiveVersionMapper.class);
        Path path = Path.of("src/main/resources/mapper/WorkspaceArchiveVersionMapper.xml");
        if (!Files.exists(path)) {
            path = Path.of("agentPlatformShared/src/main/resources/mapper/WorkspaceArchiveVersionMapper.xml");
        }
        new XMLMapperBuilder(new StringReader(Files.readString(path)), configuration,
                "WorkspaceArchiveVersionMapper.xml", configuration.getSqlFragments()).parse();

        String prefix = WorkspaceArchiveVersionMapper.class.getName() + ".";
        BoundSql restore = configuration.getMappedStatement(prefix + "findLatestRecoverable")
                .getBoundSql(Map.of("logicalWorkspaceId", "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"));
        assertThat(restore.getSql()).contains("READY").contains("PARTIAL");
        assertThat(restore.getSql()).contains("expires_at IS NULL OR expires_at > CURRENT_TIMESTAMP");

        BoundSql list = configuration.getMappedStatement(prefix + "listByLogicalWorkspaceId")
                .getBoundSql(Map.of(
                        "logicalWorkspaceId", "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                        "userId", "user-1"));
        assertThat(list.getSql()).contains("user_id");
        assertThat(list.getSql()).contains("soft_limit_exceeded");
        assertThat(list.getSql()).contains("skipped_entries");

        BoundSql byId = configuration.getMappedStatement(prefix + "findById")
                .getBoundSql(Map.of("versionId", "11111111-1111-1111-1111-111111111111"));
        assertThat(byId.getSql()).contains("expires_at IS NULL OR expires_at > CURRENT_TIMESTAMP");
        assertThat(byId.getSql()).contains("soft_limit_exceeded");
        assertThat(byId.getSql()).contains("skipped_entries");
    }
}
