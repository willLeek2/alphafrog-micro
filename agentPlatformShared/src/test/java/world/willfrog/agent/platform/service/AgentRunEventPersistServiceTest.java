package world.willfrog.agent.platform.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.entity.AgentRunTraceEvent;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentRunEventPersistServiceTest {

    @Mock
    private AgentRunMapper runMapper;
    @Mock
    private AgentRunEventMapper eventMapper;
    @Mock
    private AgentRunEventArchiveWriter archiveWriter;

    private AgentRunEventServiceTestSupport.NestedCapableTransactionManager transactionManager;
    private AgentRunEventPersistService persistService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private ListAppender<ILoggingEvent> persistLogs;

    @BeforeEach
    void setUp() {
        transactionManager = new AgentRunEventServiceTestSupport.NestedCapableTransactionManager();
        persistService = new AgentRunEventPersistService(
                runMapper, eventMapper, archiveWriter, transactionManager, null, objectMapper);
        lenient().when(archiveWriter.recordFailure()).thenReturn(1L);
        lenient().when(archiveWriter.failureTotal()).thenReturn(0L);
        lenient().when(archiveWriter.conflictTotal()).thenReturn(0L);
        Logger logger = (Logger) LoggerFactory.getLogger(AgentRunEventPersistService.class);
        persistLogs = new ListAppender<>();
        persistLogs.start();
        logger.addAppender(persistLogs);
    }

    @AfterEach
    void tearDown() {
        Logger logger = (Logger) LoggerFactory.getLogger(AgentRunEventPersistService.class);
        logger.detachAppender(persistLogs);
    }

    @Test
    void archiveFailureMarksIncompleteAndStillReturnsEvent() {
        AgentRunEvent canonical = event("run-1", 3, "PLAN_READY", "{}");
        when(eventMapper.insert(any())).thenReturn(1);
        when(eventMapper.findByRunIdAndSeq("run-1", 3)).thenReturn(canonical);
        doThrow(new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_MASK_FAILED,
                new IllegalStateException("mask failed")))
                .when(archiveWriter).archive(eq("u1"), any(), eq("{}"));
        when(runMapper.markTraceIncomplete("run-1", ArchiveStepFailure.ARCHIVE_MASK_FAILED)).thenReturn(1);
        AtomicInteger projected = new AtomicInteger();

        AgentRunEvent returned = persistService.persistAppend(
                "u1", "run-1", "PLAN_READY", "  ", 3, event -> projected.incrementAndGet());

        assertThat(returned).isSameAs(canonical);
        verify(runMapper).markTraceIncomplete("run-1", ArchiveStepFailure.ARCHIVE_MASK_FAILED);
        verify(archiveWriter).recordFailure();
        assertThat(projected.get()).isEqualTo(1);
        ILoggingEvent warning = persistLogs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .findFirst()
                .orElseThrow();
        assertThat(warning.getFormattedMessage())
                .contains("AF_TRACE_EVENT_ARCHIVE")
                .contains("event=ARCHIVE_MASK_FAILED")
                .contains("runId=run-1")
                .contains("seq=3")
                .contains("eventType=PLAN_READY")
                .contains("reason=ARCHIVE_MASK_FAILED")
                .contains("causeClass=java.lang.IllegalStateException")
                .contains("causeMessage=mask failed")
                .contains("failureTotal=1");
    }

    @Test
    void sqlExceptionDiagnosticOmitsParameterValues() {
        PSQLException withServer = mock(PSQLException.class);
        ServerErrorMessage server = mock(ServerErrorMessage.class);
        when(withServer.getSQLState()).thenReturn("42P01");
        when(withServer.getServerErrorMessage()).thenReturn(server);
        when(server.getMessage()).thenReturn("relation \"alphafrog_agent_run_trace_event\" does not exist");

        String fromServer = AgentRunEventPersistService.diagnosticMessage(withServer);
        assertThat(fromServer).contains("42P01");
        assertThat(fromServer).contains("does not exist");

        PSQLException withDetail = mock(PSQLException.class);
        when(withDetail.getSQLState()).thenReturn("23505");
        when(withDetail.getServerErrorMessage()).thenReturn(null);
        when(withDetail.getMessage()).thenReturn(
                "ERROR: relation \"alphafrog_agent_run_trace_event\" does not exist "
                        + "Detail: Key (run_id, seq)=(secret-payload, 1) already exists.");

        String fromMessage = AgentRunEventPersistService.diagnosticMessage(withDetail);
        assertThat(fromMessage).contains("23505");
        assertThat(fromMessage).contains("does not exist");
        assertThat(fromMessage).doesNotContain("secret-payload");
        assertThat(fromMessage).doesNotContain("Key (");
    }

    @Test
    void archiveConflictComparesNullableFieldsAndMarksIncomplete() {
        OffsetDateTime occurred = OffsetDateTime.parse("2026-12-25T00:00:00Z");
        AgentRunTraceEvent existing = AgentRunTraceEvent.builder()
                .payloadJson("{\"a\":1}")
                .payloadDigest("aaa")
                .eventType("PLAN_READY")
                .userId("u1")
                .traceId(null)
                .dedupeKey(null)
                .occurredAt(occurred)
                .build();
        AgentRunTraceEvent sameNulls = AgentRunTraceEvent.builder()
                .payloadJson("{\"a\":1}")
                .payloadDigest("aaa")
                .eventType("PLAN_READY")
                .userId("u1")
                .traceId(null)
                .dedupeKey(null)
                .occurredAt(occurred)
                .build();
        assertThat(AgentRunEventArchiveWriter.differingFields(existing, sameNulls)).isEmpty();

        AgentRunTraceEvent different = AgentRunTraceEvent.builder()
                .payloadJson("{\"a\":2}")
                .payloadDigest("bbb")
                .eventType("PLAN_READY")
                .userId("u1")
                .traceId("trace-1")
                .dedupeKey("k")
                .occurredAt(occurred)
                .build();
        assertThat(AgentRunEventArchiveWriter.differingFields(existing, different))
                .containsExactly("payload_json", "payload_digest", "trace_id", "dedupe_key");

        AgentRunEvent canonical = event("run-1", 4, "PLAN_READY", "{}");
        canonical.setCreatedAt(occurred);
        when(eventMapper.insert(any())).thenReturn(1);
        when(eventMapper.findByRunIdAndSeq("run-1", 4)).thenReturn(canonical);
        doThrow(new ArchiveConflictException("run-1", 4, List.of("payload_json")))
                .when(archiveWriter).archive(eq("u1"), any(), any());
        when(runMapper.markTraceIncomplete("run-1", ArchiveStepFailure.ARCHIVE_CONFLICT)).thenReturn(1);

        AgentRunEvent returned = persistService.persistAppend(
                "u1", "run-1", "PLAN_READY", "{}", 4, event -> { });

        assertThat(returned).isSameAs(canonical);
        verify(runMapper).markTraceIncomplete("run-1", ArchiveStepFailure.ARCHIVE_CONFLICT);
    }

    @Test
    void isRunSeqConflictOnlyMatchesEventTableConstraint() {
        PSQLException eventConflict = psql("23505", "alphafrog_agent_run_event_run_id_seq_key");
        assertThat(AgentRunEventService.isRunSeqConflict(
                new DuplicateKeyException("dup", eventConflict))).isTrue();

        PSQLException archiveConflict = psql("23505", "alphafrog_agent_run_trace_event_run_id_seq_key");
        assertThat(AgentRunEventService.isRunSeqConflict(
                new DuplicateKeyException("dup", archiveConflict))).isFalse();

        PSQLException otherState = psql("23503", "alphafrog_agent_run_event_run_id_seq_key");
        assertThat(AgentRunEventService.isRunSeqConflict(
                new DuplicateKeyException("fk", otherState))).isFalse();

        assertThat(AgentRunEventService.isRunSeqConflict(
                new DuplicateKeyException("bare duplicate"))).isFalse();
    }

    @Test
    void markTraceIncompleteMustAffectOneRow() {
        AgentRunEvent canonical = event("run-1", 5, "PLAN_READY", "{}");
        when(eventMapper.insert(any())).thenReturn(1);
        when(eventMapper.findByRunIdAndSeq("run-1", 5)).thenReturn(canonical);
        doThrow(new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_WRITE_FAILED))
                .when(archiveWriter).archive(any(), any(), any());
        when(runMapper.markTraceIncomplete("run-1", ArchiveStepFailure.ARCHIVE_WRITE_FAILED)).thenReturn(0);

        assertThatThrownBy(() -> persistService.persistAppend(
                "u1", "run-1", "PLAN_READY", "{}", 5, event -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("影响行数不是 1");
    }

    @Test
    void persistAppendOnceZeroRowsDoesNotArchiveOrRegisterCallback() {
        AgentRunEvent existing = event("run-1", 2, "PLAN_READY", "{}");
        when(eventMapper.insertOnce(any())).thenReturn(0);
        when(eventMapper.findByRunIdAndDedupeKey("run-1", "dk")).thenReturn(existing);
        AtomicInteger projected = new AtomicInteger();

        AgentRunEventPersistService.PersistOnceOutcome outcome = persistService.persistAppendOnce(
                "u1", "run-1", "PLAN_READY", "{}", 9, "dk",
                persisted -> {
                    projected.incrementAndGet();
                    return null;
                });

        assertThat(outcome.event()).isSameAs(existing);
        assertThat(outcome.inserted()).isFalse();
        assertThat(projected.get()).isZero();
        verify(archiveWriter, never()).archive(any(), any(), any());
        verify(runMapper, never()).markTraceIncomplete(any(), any());
    }

    @Test
    void persistAppendOnceZeroRowsAndMissingCanonicalDoesNotArchive() {
        when(eventMapper.insertOnce(any())).thenReturn(0);
        when(eventMapper.findByRunIdAndDedupeKey("run-1", "dk")).thenReturn(null);

        AgentRunEventPersistService.PersistOnceOutcome outcome = persistService.persistAppendOnce(
                "u1", "run-1", "PLAN_READY", "{}", 9, "dk", persisted -> {
                    throw new AssertionError("逻辑重复不得注册提交后回调");
                });

        assertThat(outcome.event()).isNull();
        assertThat(outcome.inserted()).isFalse();
        verify(archiveWriter, never()).archive(any(), any(), any());
        verify(runMapper, never()).markTraceIncomplete(any(), any());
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

    private static PSQLException psql(String sqlState, String constraint) {
        ServerErrorMessage server = mock(ServerErrorMessage.class);
        lenient().when(server.getConstraint()).thenReturn(constraint);
        PSQLException exception = mock(PSQLException.class);
        lenient().when(exception.getSQLState()).thenReturn(sqlState);
        lenient().when(exception.getServerErrorMessage()).thenReturn(server);
        return exception;
    }
}
