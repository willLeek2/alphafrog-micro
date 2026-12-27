package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.springframework.stereotype.Component;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运行轨迹只读查询。每次操作使用一条专用连接，不走主库 Mapper。
 */
@Component
public class AgentRunTraceReadDao {

    private static final String LIST_FILTER =
            " COALESCE(run_row.ext ->> 'child_run', 'false') <> 'true'"
                    + " AND run_row.deletion_started_at IS NULL"
                    + " AND run_row.user_hidden_at IS NULL"
                    + " AND run_row.started_at >= CURRENT_TIMESTAMP - (?::int * INTERVAL '1 day')";

    private final AgentRunTraceReadDataSourceHolder holder;

    public AgentRunTraceReadDao(AgentRunTraceReadDataSourceHolder holder) {
        this.holder = holder;
    }

    public <T> T inReadOnlyTx(SqlWork<T> work) {
        Connection connection = holder.getConnection();
        try {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (PreparedStatement timeout = connection.prepareStatement("SET LOCAL statement_timeout = 5000")) {
                timeout.execute();
            }
            T result = work.run(connection);
            connection.commit();
            return result;
        } catch (AgentRunTraceQueryException e) {
            rollbackQuietly(connection);
            throw e;
        } catch (SQLException e) {
            rollbackQuietly(connection);
            throw AgentRunTraceSql.map(e);
        } catch (RuntimeException e) {
            rollbackQuietly(connection);
            throw AgentRunTraceSql.mapThrowable(e);
        } finally {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // 关闭失败不影响已返回或已映射的结果。
            }
        }
    }

    public long countRuns(Connection connection, ListQuery query) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM alphafrog_agent_run run_row WHERE");
        sql.append(LIST_FILTER);
        appendOptionalFilters(sql, query);
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            bindFilters(statement, query, 1);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return 0L;
                }
                return rs.getLong(1);
            }
        }
    }

    public List<RunListRow> listRuns(Connection connection, ListQuery query, long offset, long pageSize)
            throws SQLException {
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT run_row.id, run_row.user_id, run_row.status, run_row.started_at, run_row.completed_at,");
        sql.append(" run_row.trace_incomplete_at, run_row.trace_incomplete_reason,");
        sql.append(" run_row.snapshot_json #>> '{observability,summary,totalDurationMs}' AS duration_camel,");
        sql.append(" run_row.snapshot_json #>> '{observability,summary,total_duration_ms}' AS duration_snake");
        if (query.includeLastError()) {
            sql.append(", run_row.last_error");
        }
        sql.append(" FROM alphafrog_agent_run run_row WHERE");
        sql.append(LIST_FILTER);
        appendOptionalFilters(sql, query);
        sql.append(" ORDER BY run_row.started_at DESC, run_row.id DESC LIMIT ? OFFSET ?");
        List<RunListRow> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            int index = bindFilters(statement, query, 1);
            statement.setLong(index++, pageSize);
            statement.setLong(index, offset);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new RunListRow(
                            rs.getString("id"),
                            rs.getString("user_id"),
                            rs.getString("status"),
                            iso(rs, "started_at"),
                            iso(rs, "completed_at"),
                            parseDuration(rs.getString("duration_camel"), rs.getString("duration_snake")),
                            rs.getObject("trace_incomplete_at") != null,
                            iso(rs, "trace_incomplete_at"),
                            rs.getString("trace_incomplete_reason"),
                            query.includeLastError() ? rs.getString("last_error") : null
                    ));
                }
            }
        }
        return rows;
    }

    public Map<String, ArchiveCount> archiveCounts(Connection connection, Collection<String> runIds)
            throws SQLException {
        Map<String, ArchiveCount> result = new LinkedHashMap<>();
        if (runIds == null || runIds.isEmpty()) {
            return result;
        }
        String sql = "SELECT run_id, COUNT(*) AS archive_event_count, MAX(occurred_at) AS last_event_occurred_at"
                + " FROM alphafrog_agent_run_trace_event WHERE run_id = ANY(?) GROUP BY run_id";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            Array array = connection.createArrayOf("varchar", runIds.toArray(String[]::new));
            statement.setArray(1, array);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString("run_id"), new ArchiveCount(
                            rs.getLong("archive_event_count"),
                            iso(rs, "last_event_occurred_at")));
                }
            }
        }
        return result;
    }

    public RunSummaryRow findRun(Connection connection, String runId, boolean includeBodies) throws SQLException {
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT id, user_id, status, started_at, completed_at, trace_incomplete_at, trace_incomplete_reason,");
        sql.append(" snapshot_json #>> '{observability,summary,totalDurationMs}' AS duration_camel,");
        sql.append(" snapshot_json #>> '{observability,summary,total_duration_ms}' AS duration_snake");
        if (includeBodies) {
            sql.append(", plan_json::text AS plan_json, snapshot_json::text AS snapshot_json, last_error");
        }
        sql.append(" FROM alphafrog_agent_run WHERE id = ?");
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            statement.setString(1, runId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new RunSummaryRow(
                        rs.getString("id"),
                        rs.getString("user_id"),
                        rs.getString("status"),
                        iso(rs, "started_at"),
                        iso(rs, "completed_at"),
                        parseDuration(rs.getString("duration_camel"), rs.getString("duration_snake")),
                        rs.getObject("trace_incomplete_at") != null,
                        iso(rs, "trace_incomplete_at"),
                        rs.getString("trace_incomplete_reason"),
                        includeBodies ? rs.getString("plan_json") : null,
                        includeBodies ? rs.getString("snapshot_json") : null,
                        includeBodies ? rs.getString("last_error") : null
                );
            }
        }
    }

    public long countArchiveEvents(Connection connection, String runId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM alphafrog_agent_run_trace_event WHERE run_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    public long countTraceCalls(Connection connection, String runId) throws SQLException {
        String sql = "SELECT COUNT(DISTINCT trace_id) FROM alphafrog_agent_run_trace_detail WHERE run_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    public String lastEventOccurredAt(Connection connection, String runId) throws SQLException {
        String sql = "SELECT MAX(occurred_at) AS last_event_occurred_at"
                + " FROM alphafrog_agent_run_trace_event WHERE run_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return iso(rs, "last_event_occurred_at");
            }
        }
    }

    public void streamEvents(Connection connection, String runId, long afterSeq, long fetchLimit,
                             EventRowHandler handler) throws SQLException {
        String sql = "SELECT seq, event_type, payload_truncated, occurred_at, archived_at, trace_id, payload_json"
                + " FROM alphafrog_agent_run_trace_event"
                + " WHERE run_id = ? AND seq > ? ORDER BY seq ASC LIMIT ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setFetchSize(20);
            statement.setString(1, runId);
            statement.setLong(2, afterSeq);
            statement.setLong(3, fetchLimit);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    EventRow row = new EventRow(
                            rs.getLong("seq"),
                            rs.getString("event_type"),
                            rs.getBoolean("payload_truncated"),
                            iso(rs, "occurred_at"),
                            iso(rs, "archived_at"),
                            rs.getString("trace_id"),
                            rs.getString("payload_json")
                    );
                    if (!handler.onRow(row)) {
                        return;
                    }
                }
            }
        }
    }

    public List<TraceCallRow> listTraceCalls(Connection connection, String runId, Long afterCallSeq,
                                             String afterTraceId, long fetchLimit) throws SQLException {
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT trace_id, call_seq, MIN(occurred_at) AS occurred_at,");
        sql.append(" BOOL_OR(content_truncated) AS truncated,");
        sql.append(" ARRAY_AGG(DISTINCT content_type) AS content_types");
        sql.append(" FROM alphafrog_agent_run_trace_detail WHERE run_id = ?");
        if (afterCallSeq != null) {
            sql.append(" AND (call_seq > ? OR (call_seq = ? AND trace_id > ?))");
        }
        sql.append(" GROUP BY trace_id, call_seq ORDER BY call_seq ASC, trace_id ASC LIMIT ?");
        List<TraceCallRow> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            int index = 1;
            statement.setString(index++, runId);
            if (afterCallSeq != null) {
                statement.setLong(index++, afterCallSeq);
                statement.setLong(index++, afterCallSeq);
                statement.setString(index++, afterTraceId);
            }
            statement.setLong(index, fetchLimit);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new TraceCallRow(
                            rs.getString("trace_id"),
                            rs.getLong("call_seq"),
                            iso(rs, "occurred_at"),
                            rs.getBoolean("truncated"),
                            readTextArray(rs, "content_types")
                    ));
                }
            }
        }
        return rows;
    }

    public List<EventRow> eventsForTraceIds(Connection connection, String runId, Collection<String> traceIds)
            throws SQLException {
        List<EventRow> rows = new ArrayList<>();
        if (traceIds == null || traceIds.isEmpty()) {
            return rows;
        }
        String sql = "SELECT seq, event_type, payload_truncated, occurred_at, archived_at, trace_id, payload_json"
                + " FROM alphafrog_agent_run_trace_event"
                + " WHERE run_id = ? AND trace_id = ANY(?) ORDER BY seq DESC";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setFetchSize(20);
            statement.setString(1, runId);
            statement.setArray(2, connection.createArrayOf("varchar", traceIds.toArray(String[]::new)));
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new EventRow(
                            rs.getLong("seq"),
                            rs.getString("event_type"),
                            rs.getBoolean("payload_truncated"),
                            iso(rs, "occurred_at"),
                            iso(rs, "archived_at"),
                            rs.getString("trace_id"),
                            rs.getString("payload_json")
                    ));
                }
            }
        }
        return rows;
    }

    public boolean traceCallExists(Connection connection, String runId, String traceId) throws SQLException {
        String sql = "SELECT 1 FROM alphafrog_agent_run_trace_detail WHERE run_id = ? AND trace_id = ? LIMIT 1";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, traceId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    public List<DetailChunkRow> listTraceCallChunks(Connection connection, String runId, String traceId,
                                                    boolean includeContent) throws SQLException {
        String sql = includeContent
                ? "SELECT call_seq, content_type, chunk_no, chunk_total, content_truncated, occurred_at, content"
                + " FROM alphafrog_agent_run_trace_detail WHERE run_id = ? AND trace_id = ?"
                + " ORDER BY content_type ASC, chunk_no ASC"
                : "SELECT call_seq, content_type, chunk_no, chunk_total, content_truncated, occurred_at"
                + " FROM alphafrog_agent_run_trace_detail WHERE run_id = ? AND trace_id = ?"
                + " ORDER BY content_type ASC, chunk_no ASC";
        List<DetailChunkRow> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, traceId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new DetailChunkRow(
                            rs.getLong("call_seq"),
                            rs.getString("content_type"),
                            rs.getInt("chunk_no"),
                            rs.getInt("chunk_total"),
                            rs.getBoolean("content_truncated"),
                            iso(rs, "occurred_at"),
                            includeContent ? rs.getString("content") : null
                    ));
                }
            }
        }
        return rows;
    }

    private static void appendOptionalFilters(StringBuilder sql, ListQuery query) {
        if (query.status() != null) {
            sql.append(" AND run_row.status = ?");
        }
        if (query.userId() != null) {
            sql.append(" AND run_row.user_id = ?");
        }
        if (query.traceIncomplete() != null) {
            sql.append(query.traceIncomplete()
                    ? " AND run_row.trace_incomplete_at IS NOT NULL"
                    : " AND run_row.trace_incomplete_at IS NULL");
        }
    }

    private static int bindFilters(PreparedStatement statement, ListQuery query, int start) throws SQLException {
        int index = start;
        statement.setInt(index++, (int) query.days());
        if (query.status() != null) {
            statement.setString(index++, query.status());
        }
        if (query.userId() != null) {
            statement.setString(index++, query.userId());
        }
        return index;
    }

    private static List<String> readTextArray(ResultSet rs, String column) throws SQLException {
        Array array = rs.getArray(column);
        if (array == null) {
            return List.of();
        }
        Object raw = array.getArray();
        if (!(raw instanceof Object[] values)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            if (value != null) {
                result.add(String.valueOf(value));
            }
        }
        return result;
    }

    static long parseDuration(String camel, String snake) {
        Long first = parseNonNegativeLong(camel);
        if (first != null) {
            return first;
        }
        Long second = parseNonNegativeLong(snake);
        return second == null ? 0L : second;
    }

    private static Long parseNonNegativeLong(String raw) {
        if (raw == null || raw.isBlank() || !raw.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
            return null;
        }
        try {
            long value = Long.parseLong(raw);
            return value >= 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String iso(ResultSet rs, String column) throws SQLException {
        try {
            OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
            return value == null ? null : value.toString();
        } catch (SQLException ignored) {
            Timestamp timestamp = rs.getTimestamp(column);
            if (timestamp == null) {
                return null;
            }
            return timestamp.toInstant().atOffset(ZoneOffset.UTC).toString();
        }
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // 回滚失败时仍关闭连接。
        }
    }

    @FunctionalInterface
    public interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface EventRowHandler {
        boolean onRow(EventRow row) throws SQLException;
    }

    public record ListQuery(
            String status,
            String userId,
            long days,
            Boolean traceIncomplete,
            boolean includeLastError
    ) {
    }

    public record RunListRow(
            String runId,
            String userId,
            String status,
            String startedAt,
            String completedAt,
            long durationMs,
            boolean traceIncomplete,
            String traceIncompleteAt,
            String traceIncompleteReason,
            String lastError
    ) {
    }

    public record ArchiveCount(long archiveEventCount, String lastEventOccurredAt) {
    }

    public record RunSummaryRow(
            String runId,
            String userId,
            String status,
            String startedAt,
            String completedAt,
            long durationMs,
            boolean traceIncomplete,
            String traceIncompleteAt,
            String traceIncompleteReason,
            String planJson,
            String snapshotJson,
            String lastError
    ) {
    }

    public record EventRow(
            long seq,
            String eventType,
            boolean payloadTruncated,
            String occurredAt,
            String archivedAt,
            String traceId,
            String payloadJson
    ) {
    }

    public record TraceCallRow(
            String traceId,
            long callSeq,
            String occurredAt,
            boolean truncated,
            List<String> contentTypes
    ) {
    }

    public record DetailChunkRow(
            long callSeq,
            String contentType,
            int chunkNo,
            int chunkTotal,
            boolean truncated,
            String occurredAt,
            String content
    ) {
    }
}
