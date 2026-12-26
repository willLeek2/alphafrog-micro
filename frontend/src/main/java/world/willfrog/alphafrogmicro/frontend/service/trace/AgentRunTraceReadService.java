package world.willfrog.alphafrogmicro.frontend.service.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentExternalObservabilityMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 运行轨迹只读查询。不注入运行控制、写入或清理服务。
 */
@Service
public class AgentRunTraceReadService {

    static final long EVENT_PAGE_BUDGET_BYTES = 8L * 1024L * 1024L;
    private static final ObjectMapper OUTBOUND_JSON = new ObjectMapper();

    private final AgentRunTraceReadDao dao;

    public AgentRunTraceReadService(AgentRunTraceReadDao dao) {
        this.dao = dao;
    }

    public Map<String, Object> listRuns(
            String status,
            String userId,
            long page,
            long pageSize,
            long days,
            Boolean traceIncomplete,
            boolean canViewTraceBodies
    ) {
        AgentRunTraceReadDao.ListQuery query = new AgentRunTraceReadDao.ListQuery(
                status, userId, days, traceIncomplete, canViewTraceBodies);
        return dao.inReadOnlyTx(connection -> {
            long total = dao.countRuns(connection, query);
            long offset = AgentRunTraceQueryParams.offsetOrInvalid(page, pageSize);
            List<Map<String, Object>> items = new ArrayList<>();
            if (offset < total) {
                List<AgentRunTraceReadDao.RunListRow> rows = dao.listRuns(connection, query, offset, pageSize);
                List<String> runIds = rows.stream().map(AgentRunTraceReadDao.RunListRow::runId).toList();
                Map<String, AgentRunTraceReadDao.ArchiveCount> counts = dao.archiveCounts(connection, runIds);
                for (AgentRunTraceReadDao.RunListRow row : rows) {
                    items.add(toListItem(row, counts.get(row.runId()), canViewTraceBodies));
                }
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", items);
            payload.put("total", total);
            payload.put("page", page);
            payload.put("pageSize", pageSize);
            payload.put("canViewTraceBodies", canViewTraceBodies);
            return payload;
        });
    }

    public Map<String, Object> getSummary(String runId, boolean canViewTraceBodies) {
        return dao.inReadOnlyTx(connection -> {
            AgentRunTraceReadDao.RunSummaryRow run = dao.findRun(connection, runId, canViewTraceBodies);
            long archiveEventCount = dao.countArchiveEvents(connection, runId);
            long traceCallCount = dao.countTraceCalls(connection, runId);
            if (run == null && archiveEventCount == 0L && traceCallCount == 0L) {
                throw AgentRunTraceQueryException.notFound("RUN_NOT_FOUND", "运行不存在");
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("run", run == null ? null : toRunObject(run, canViewTraceBodies));
            payload.put("runRecordUnavailableReason", run == null ? "RUN_RECORD_NOT_FOUND" : null);
            payload.put("archiveEventCount", archiveEventCount);
            payload.put("lastEventOccurredAt", dao.lastEventOccurredAt(connection, runId));
            payload.put("traceCallCount", traceCallCount);
            payload.put("canViewTraceBodies", canViewTraceBodies);
            return payload;
        });
    }

    public Map<String, Object> listEvents(String runId, long afterSeq, long limit, boolean canViewTraceBodies) {
        return dao.inReadOnlyTx(connection -> {
            long total = dao.countArchiveEvents(connection, runId);
            List<Map<String, Object>> items = new ArrayList<>();
            boolean[] hasMore = {false};
            long[] bytes = {0L};
            dao.streamEvents(connection, runId, afterSeq, limit + 1L, row -> {
                if (items.size() >= limit) {
                    hasMore[0] = true;
                    return false;
                }
                int payloadBytes = row.payloadJson() == null
                        ? 0
                        : row.payloadJson().getBytes(StandardCharsets.UTF_8).length;
                if (!items.isEmpty() && bytes[0] + payloadBytes > EVENT_PAGE_BUDGET_BYTES) {
                    hasMore[0] = true;
                    return false;
                }
                bytes[0] += payloadBytes;
                items.add(toEventItem(row, canViewTraceBodies));
                return true;
            });
            Long nextAfterSeq = items.isEmpty()
                    ? afterSeq
                    : (Long) items.get(items.size() - 1).get("seq");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", items);
            payload.put("hasMore", hasMore[0]);
            payload.put("nextAfterSeq", nextAfterSeq);
            payload.put("unavailableReason", total == 0L ? "ARCHIVE_EVENTS_UNAVAILABLE" : null);
            payload.put("canViewTraceBodies", canViewTraceBodies);
            return payload;
        });
    }

    public Map<String, Object> listTraceCalls(
            String runId,
            Long afterCallSeq,
            String afterTraceId,
            long limit,
            boolean canViewTraceBodies
    ) {
        return dao.inReadOnlyTx(connection -> {
            long total = dao.countTraceCalls(connection, runId);
            List<AgentRunTraceReadDao.TraceCallRow> rows =
                    dao.listTraceCalls(connection, runId, afterCallSeq, afterTraceId, limit + 1L);
            boolean hasMore = rows.size() > limit;
            if (hasMore) {
                rows = new ArrayList<>(rows.subList(0, (int) limit));
            }
            List<String> traceIds = rows.stream().map(AgentRunTraceReadDao.TraceCallRow::traceId).toList();
            Map<String, AgentRunTraceEventPayloadParser.Extracted> matched =
                    matchCallMetadata(dao.eventsForTraceIds(connection, runId, traceIds));
            List<Map<String, Object>> items = new ArrayList<>();
            for (AgentRunTraceReadDao.TraceCallRow row : rows) {
                items.add(toCallItem(row, matched.get(row.traceId()), canViewTraceBodies));
            }
            Long nextAfterCallSeq = items.isEmpty() ? null : (Long) items.get(items.size() - 1).get("callSeq");
            String nextAfterTraceId = items.isEmpty() ? null : (String) items.get(items.size() - 1).get("traceId");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", items);
            payload.put("nextAfterCallSeq", nextAfterCallSeq);
            payload.put("nextAfterTraceId", nextAfterTraceId);
            payload.put("hasMore", hasMore);
            payload.put("unavailableReason", total == 0L ? "TRACE_CONTENT_UNAVAILABLE" : null);
            payload.put("canViewTraceBodies", canViewTraceBodies);
            return payload;
        });
    }

    public Map<String, Object> getTraceCall(
            String runId,
            String traceId,
            boolean includeThinking,
            boolean canViewTraceBodies
    ) {
        boolean selectContent = canViewTraceBodies;
        return dao.inReadOnlyTx(connection -> {
            if (!dao.traceCallExists(connection, runId, traceId)) {
                throw AgentRunTraceQueryException.notFound("TRACE_CALL_NOT_FOUND", "调用不存在");
            }
            List<AgentRunTraceReadDao.DetailChunkRow> chunks =
                    dao.listTraceCallChunks(connection, runId, traceId, selectContent);
            Set<String> present = new HashSet<>();
            List<AgentRunTraceContentAssembler.Chunk> assembled = new ArrayList<>();
            Long callSeq = null;
            String occurredAt = null;
            boolean truncated = false;
            for (AgentRunTraceReadDao.DetailChunkRow chunk : chunks) {
                present.add(chunk.contentType());
                if (callSeq == null) {
                    callSeq = chunk.callSeq();
                }
                if (occurredAt == null
                        || (chunk.occurredAt() != null && chunk.occurredAt().compareTo(occurredAt) < 0)) {
                    occurredAt = chunk.occurredAt();
                }
                if (chunk.truncated()) {
                    truncated = true;
                }
                assembled.add(new AgentRunTraceContentAssembler.Chunk(
                        chunk.contentType(),
                        chunk.chunkNo(),
                        chunk.chunkTotal(),
                        chunk.truncated(),
                        chunk.occurredAt(),
                        chunk.content()
                ));
            }
            Map<String, AgentRunTraceEventPayloadParser.Extracted> matched =
                    matchCallMetadata(dao.eventsForTraceIds(connection, runId, List.of(traceId)));
            AgentRunTraceEventPayloadParser.Extracted extracted = matched.get(traceId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("traceId", traceId);
            payload.put("callSeq", callSeq == null ? 0L : callSeq);
            payload.put("occurredAt", occurredAt);
            payload.put("contentTypes", AgentRunTraceContentAssembler.orderedTypes(present));
            payload.put("kind", AgentRunTraceContentAssembler.kindOf(present));
            payload.put("truncated", truncated);
            putCallErrorFields(payload, extracted, canViewTraceBodies);
            payload.put("contents", AgentRunTraceContentAssembler.assemble(
                    assembled, canViewTraceBodies, includeThinking));
            payload.put("canViewTraceBodies", canViewTraceBodies);
            return payload;
        });
    }

    private static Map<String, Object> toListItem(
            AgentRunTraceReadDao.RunListRow row,
            AgentRunTraceReadDao.ArchiveCount count,
            boolean canViewTraceBodies
    ) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("runId", row.runId());
        item.put("userId", row.userId());
        item.put("status", row.status());
        item.put("startedAt", row.startedAt());
        item.put("completedAt", row.completedAt());
        item.put("durationMs", row.durationMs());
        item.put("traceIncomplete", row.traceIncomplete());
        item.put("traceIncompleteAt", row.traceIncompleteAt());
        item.put("traceIncompleteReason", row.traceIncomplete() ? row.traceIncompleteReason() : null);
        item.put("archiveEventCount", count == null ? 0L : count.archiveEventCount());
        item.put("lastEventOccurredAt", count == null ? null : count.lastEventOccurredAt());
        if (canViewTraceBodies) {
            item.put("lastErrorPreview", AgentExternalObservabilityMapper.safePreview(row.lastError(), 2000));
            item.put("lastErrorUnavailableReason", null);
        } else {
            item.put("lastErrorPreview", null);
            item.put("lastErrorUnavailableReason", "REDACTED_BY_ROLE");
        }
        return item;
    }

    private static Map<String, Object> toRunObject(
            AgentRunTraceReadDao.RunSummaryRow row,
            boolean canViewTraceBodies
    ) {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("runId", row.runId());
        run.put("userId", row.userId());
        run.put("status", row.status());
        run.put("startedAt", row.startedAt());
        run.put("completedAt", row.completedAt());
        run.put("durationMs", row.durationMs());
        run.put("traceIncomplete", row.traceIncomplete());
        run.put("traceIncompleteAt", row.traceIncompleteAt());
        run.put("traceIncompleteReason", row.traceIncomplete() ? row.traceIncompleteReason() : null);
        if (canViewTraceBodies) {
            run.put("planJson", AgentExternalObservabilityMapper.parseToJson(
                    OUTBOUND_JSON, row.planJson(), AgentExternalObservabilityMapper.View.ADMIN));
            run.put("snapshotJson", AgentExternalObservabilityMapper.parseToJson(
                    OUTBOUND_JSON, row.snapshotJson(), AgentExternalObservabilityMapper.View.ADMIN));
            run.put("lastErrorPreview", AgentExternalObservabilityMapper.safePreview(row.lastError(), 10_000));
            run.put("bodyUnavailableReason", null);
        } else {
            run.put("planJson", null);
            run.put("snapshotJson", null);
            run.put("lastErrorPreview", null);
            run.put("bodyUnavailableReason", "REDACTED_BY_ROLE");
        }
        return run;
    }

    private static Map<String, Object> toEventItem(
            AgentRunTraceReadDao.EventRow row,
            boolean canViewTraceBodies
    ) {
        AgentRunTraceEventPayloadParser.Extracted extracted =
                AgentRunTraceEventPayloadParser.parse(row.payloadJson());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("seq", row.seq());
        item.put("eventType", row.eventType());
        item.put("payloadTruncated", row.payloadTruncated());
        item.put("occurredAt", row.occurredAt());
        item.put("archivedAt", row.archivedAt());
        item.put("traceId", row.traceId());
        item.put("toolName", extracted.payloadValid() ? extracted.toolName() : null);
        item.put("durationMs", extracted.payloadValid() ? extracted.durationMs() : null);
        item.put("hasError", extracted.payloadValid() ? extracted.hasError() : null);
        item.put("errorCode", extracted.payloadValid() ? extracted.errorCode() : null);
        item.put("payloadValid", extracted.payloadValid());
        if (canViewTraceBodies) {
            item.put("payloadJson", row.payloadJson());
            item.put("payloadUnavailableReason", null);
            item.put("errorMessage", extracted.payloadValid() ? extracted.errorMessage() : null);
            item.put("errorMessageUnavailableReason", null);
        } else {
            item.put("payloadJson", null);
            item.put("payloadUnavailableReason", "REDACTED_BY_ROLE");
            item.put("errorMessage", null);
            item.put("errorMessageUnavailableReason", "REDACTED_BY_ROLE");
        }
        return item;
    }

    private static Map<String, AgentRunTraceEventPayloadParser.Extracted> matchCallMetadata(
            List<AgentRunTraceReadDao.EventRow> events
    ) {
        Map<String, AgentRunTraceEventPayloadParser.Extracted> matched = new LinkedHashMap<>();
        Map<String, String> toolNames = new LinkedHashMap<>();
        Map<String, Long> durations = new LinkedHashMap<>();
        Map<String, Boolean> errors = new LinkedHashMap<>();
        Map<String, String> errorCodes = new LinkedHashMap<>();
        Map<String, String> errorMessages = new LinkedHashMap<>();
        for (AgentRunTraceReadDao.EventRow event : events) {
            if (event.traceId() == null) {
                continue;
            }
            AgentRunTraceEventPayloadParser.Extracted extracted =
                    AgentRunTraceEventPayloadParser.parse(event.payloadJson());
            if (!extracted.payloadValid()) {
                continue;
            }
            if (extracted.toolName() != null) {
                toolNames.putIfAbsent(event.traceId(), extracted.toolName());
            }
            if (extracted.durationMs() != null) {
                durations.putIfAbsent(event.traceId(), extracted.durationMs());
            }
            if (extracted.hasError() != null && !errors.containsKey(event.traceId())) {
                errors.put(event.traceId(), extracted.hasError());
                errorCodes.put(event.traceId(), extracted.errorCode());
                errorMessages.put(event.traceId(), extracted.errorMessage());
            }
        }
        Set<String> ids = new HashSet<>();
        ids.addAll(toolNames.keySet());
        ids.addAll(durations.keySet());
        ids.addAll(errors.keySet());
        for (AgentRunTraceReadDao.EventRow event : events) {
            if (event.traceId() != null) {
                ids.add(event.traceId());
            }
        }
        for (String traceId : ids) {
            matched.put(traceId, new AgentRunTraceEventPayloadParser.Extracted(
                    true,
                    toolNames.get(traceId),
                    durations.get(traceId),
                    errors.get(traceId),
                    errorCodes.get(traceId),
                    errorMessages.get(traceId)
            ));
        }
        return matched;
    }

    private static Map<String, Object> toCallItem(
            AgentRunTraceReadDao.TraceCallRow row,
            AgentRunTraceEventPayloadParser.Extracted extracted,
            boolean canViewTraceBodies
    ) {
        Set<String> present = new HashSet<>();
        if (row.contentTypes() != null) {
            present.addAll(row.contentTypes());
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("traceId", row.traceId());
        item.put("callSeq", row.callSeq());
        item.put("occurredAt", row.occurredAt());
        item.put("contentTypes", AgentRunTraceContentAssembler.orderedTypes(present));
        item.put("kind", AgentRunTraceContentAssembler.kindOf(present));
        item.put("truncated", row.truncated());
        putCallErrorFields(item, extracted, canViewTraceBodies);
        return item;
    }

    private static void putCallErrorFields(
            Map<String, Object> item,
            AgentRunTraceEventPayloadParser.Extracted extracted,
            boolean canViewTraceBodies
    ) {
        item.put("toolName", extracted == null ? null : extracted.toolName());
        item.put("durationMs", extracted == null ? null : extracted.durationMs());
        item.put("hasError", extracted == null ? null : extracted.hasError());
        item.put("errorCode", extracted == null ? null : extracted.errorCode());
        if (canViewTraceBodies) {
            item.put("errorMessage", extracted == null ? null : extracted.errorMessage());
            item.put("errorMessageUnavailableReason", null);
        } else {
            item.put("errorMessage", null);
            item.put("errorMessageUnavailableReason", "REDACTED_BY_ROLE");
        }
    }

}
