package world.willfrog.agent.platform.artifact;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.mapper.AgentRunArtifactMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;

class AgentRunArtifactPersisterTest {

    private final AgentRunArtifactMapper mapper = mock(AgentRunArtifactMapper.class);
    private final AgentRunArtifactPersister persister = new AgentRunArtifactPersister(mapper);

    @Test
    void insertIgnoreThenReturnsTheIncomingRow() {
        AgentRunArtifact row = sample("chart.csv");
        when(mapper.insertIgnore(row)).thenReturn(1);

        assertThat(persister.persist(row)).isSameAs(row);
        verify(mapper).insertIgnore(row);
        verify(mapper, never()).findByIdentity("run-1", "task-1", "chart.csv");
    }

    @Test
    void conflictReReadsByIdentityAndDoesNotDuplicate() {
        AgentRunArtifact requested = sample("chart.csv");
        AgentRunArtifact existing = requested.toBuilder().id(9L).build();
        when(mapper.insertIgnore(requested)).thenReturn(0);
        when(mapper.findByIdentity("run-1", "task-1", "chart.csv")).thenReturn(existing);

        AgentRunArtifact result = persister.persist(requested);

        assertThat(result).isSameAs(existing);
        assertThat(result.getId()).isEqualTo(9L);
        verify(mapper).insertIgnore(requested);
        verify(mapper).findByIdentity("run-1", "task-1", "chart.csv");
    }

    private static AgentRunArtifact sample(String filename) {
        return AgentRunArtifact.builder()
                .artifactId(AgentRunArtifact.stableArtifactId("run-1", "task-1", filename))
                .runId("run-1")
                .userId("u1")
                .taskId("task-1")
                .toolCallId("call-1")
                .artifactType(AgentRunArtifact.TYPE_RUN_OUTPUT)
                .filename(filename)
                .relativePath("run_output/run-1/task-1/" + filename)
                .contentType(AgentRunArtifact.contentTypeForFilename(filename))
                .sizeBytes(12L)
                .checksum("abc")
                .source(AgentRunArtifact.SOURCE_SANDBOX_HARVEST)
                .build();
    }
}
