package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.entity.AgentRunTraceEvent;
import world.willfrog.agent.platform.mapper.AgentRunTraceEventMapper;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentRunEventArchiveWriterTest {

    @Mock
    private AgentRunTraceEventMapper archiveEventMapper;
    @Mock
    private AgentRunEventArchiveSecretListProvider secretListProvider;

    private AgentRunEventArchiveWriter writer;

    @BeforeEach
    void setUp() {
        writer = new AgentRunEventArchiveWriter(
                archiveEventMapper, secretListProvider, null, new ObjectMapper());
    }

    @Test
    void insertsMaskedPayloadAndSha256WhenRowIsNew() {
        when(secretListProvider.listSecrets()).thenReturn(List.of("supersecret-key"));
        when(archiveEventMapper.insertIgnore(any())).thenReturn(1);
        AgentRunEvent canonical = event("run-1", 3, "PLAN_READY",
                "{\"trace_id\":\"trace-abc\",\"note\":\"supersecret-key\"}");

        writer.archive("u1", canonical, canonical.getPayloadJson());

        ArgumentCaptor<AgentRunTraceEvent> captor = ArgumentCaptor.forClass(AgentRunTraceEvent.class);
        verify(archiveEventMapper).insertIgnore(captor.capture());
        verify(archiveEventMapper, never()).findByRunIdAndSeq(any(), anyInt());
        AgentRunTraceEvent row = captor.getValue();
        assertThat(row.getRunId()).isEqualTo("run-1");
        assertThat(row.getUserId()).isEqualTo("u1");
        assertThat(row.getSeq()).isEqualTo(3);
        assertThat(row.getEventType()).isEqualTo("PLAN_READY");
        assertThat(row.getPayloadJson()).doesNotContain("supersecret-key");
        assertThat(row.getPayloadTruncated()).isFalse();
        assertThat(row.getPayloadDigest()).isEqualTo(AgentRunEventArchiveWriter.sha256Hex(row.getPayloadJson()));
        assertThat(row.getPayloadDigest()).hasSize(64);
        assertThat(row.getTraceId()).isEqualTo("trace-abc");
        assertThat(row.getSource()).isEqualTo(AgentRunEventArchiveWriter.SOURCE_LIVE);
        assertThat(row.getOccurredAt()).isEqualTo(canonical.getCreatedAt());
        assertThat(row.getExpiresAt()).isEqualTo(canonical.getCreatedAt().plusDays(180));
    }

    @Test
    void identicalConflictIsIdempotent() {
        String payload = "{\"a\":1}";
        AgentRunEvent canonical = event("run-1", 4, "PLAN_READY", payload);
        AgentRunTraceEvent existing = AgentRunTraceEvent.builder()
                .runId("run-1")
                .userId("u1")
                .seq(4)
                .eventType("PLAN_READY")
                .payloadJson(payload)
                .payloadDigest(AgentRunEventArchiveWriter.sha256Hex(payload))
                .traceId(null)
                .source(AgentRunEventArchiveWriter.SOURCE_LIVE)
                .dedupeKey(null)
                .occurredAt(canonical.getCreatedAt())
                .build();
        when(secretListProvider.listSecrets()).thenReturn(List.of());
        when(archiveEventMapper.insertIgnore(any())).thenReturn(0);
        when(archiveEventMapper.findByRunIdAndSeq("run-1", 4)).thenReturn(existing);

        writer.archive("u1", canonical, payload);

        verify(archiveEventMapper).findByRunIdAndSeq("run-1", 4);
        assertThat(writer.conflictTotal()).isZero();
    }

    @Test
    void differingConflictThrowsArchiveConflict() {
        AgentRunEvent canonical = event("run-1", 4, "PLAN_READY", "{\"a\":2}");
        AgentRunTraceEvent existing = AgentRunTraceEvent.builder()
                .runId("run-1")
                .userId("u1")
                .seq(4)
                .eventType("PLAN_READY")
                .payloadJson("{\"a\":1}")
                .payloadDigest("aaa")
                .traceId(null)
                .source(AgentRunEventArchiveWriter.SOURCE_LIVE)
                .dedupeKey(null)
                .occurredAt(canonical.getCreatedAt())
                .build();
        when(secretListProvider.listSecrets()).thenReturn(List.of());
        when(archiveEventMapper.insertIgnore(any())).thenReturn(0);
        when(archiveEventMapper.findByRunIdAndSeq("run-1", 4)).thenReturn(existing);

        assertThatThrownBy(() -> writer.archive("u1", canonical, "{\"a\":2}"))
                .isInstanceOf(ArchiveConflictException.class)
                .extracting(failure -> ((ArchiveConflictException) failure).reasonCode())
                .isEqualTo(ArchiveStepFailure.ARCHIVE_CONFLICT);
        assertThat(writer.conflictTotal()).isEqualTo(1);
    }

    @Test
    void conflictWithoutExistingRowIsWriteFailure() {
        AgentRunEvent canonical = event("run-1", 4, "PLAN_READY", "{}");
        when(secretListProvider.listSecrets()).thenReturn(List.of());
        when(archiveEventMapper.insertIgnore(any())).thenReturn(0);
        when(archiveEventMapper.findByRunIdAndSeq("run-1", 4)).thenReturn(null);

        assertThatThrownBy(() -> writer.archive("u1", canonical, "{}"))
                .isInstanceOf(ArchiveStepFailure.class)
                .extracting(failure -> ((ArchiveStepFailure) failure).reasonCode())
                .isEqualTo(ArchiveStepFailure.ARCHIVE_WRITE_FAILED);
    }

    @Test
    void secretListFailureIsMaskFailed() {
        AgentRunEvent canonical = event("run-1", 1, "PLAN_READY", "{}");
        when(secretListProvider.listSecrets()).thenThrow(
                new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_MASK_FAILED,
                        new IllegalStateException("nacos")));

        assertThatThrownBy(() -> writer.archive("u1", canonical, "{}"))
                .isInstanceOf(ArchiveStepFailure.class)
                .extracting(failure -> ((ArchiveStepFailure) failure).reasonCode())
                .isEqualTo(ArchiveStepFailure.ARCHIVE_MASK_FAILED);
        verify(archiveEventMapper, never()).insertIgnore(any());
    }

    @Test
    void secretListRuntimeExceptionIsMaskFailed() {
        AgentRunEvent canonical = event("run-1", 1, "PLAN_READY", "{}");
        when(secretListProvider.listSecrets()).thenThrow(new IllegalStateException("loader boom"));

        assertThatThrownBy(() -> writer.archive("u1", canonical, "{}"))
                .isInstanceOf(ArchiveStepFailure.class)
                .extracting(failure -> ((ArchiveStepFailure) failure).reasonCode())
                .isEqualTo(ArchiveStepFailure.ARCHIVE_MASK_FAILED);
        verify(archiveEventMapper, never()).insertIgnore(any());
    }

    @Test
    void extractTraceIdSkipsBlankAndOverlongThenTakesNextKey() {
        String overlong = "x".repeat(AgentRunEventArchiveWriter.TRACE_ID_MAX_LENGTH + 1);
        String json = "{\"trace_id\":\"  \",\"llm_call_id\":\"" + overlong
                + "\",\"tool_call_id\":\"tool-1\"}";
        assertThat(writer.extractTraceId(json)).isEqualTo("tool-1");
        assertThat(writer.extractTraceId("not-json")).isNull();
        assertThat(writer.extractTraceId("[1,2]")).isNull();
        assertThat(writer.extractTraceId(" ")).isNull();
    }

    private static AgentRunEvent event(String runId, int seq, String type, String payload) {
        AgentRunEvent event = new AgentRunEvent();
        event.setRunId(runId);
        event.setSeq(seq);
        event.setEventType(type);
        event.setPayloadJson(payload);
        event.setCreatedAt(OffsetDateTime.parse("2026-12-25T00:00:00Z"));
        return event;
    }
}
