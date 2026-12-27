package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 运行事件数据库写入的独立事务 Bean。
 *
 * <p>{@link #persistAppend} 与 {@link #persistAppendOnce} 使用 {@code REQUIRED} 事务：
 * 调用方没有事务时创建并提交，已有事务时加入。归档 SQL 放在 {@code NESTED} 保存点内，
 * 失败只回滚归档，再在外层事务写入轨迹不完整标记。本类 Mapper 与写入器都不加事务注解。</p>
 */
@Service
@Slf4j
public class AgentRunEventPersistService {

    /** 提交后把已落库事件投射到 Redis 与实时频道。 */
    @FunctionalInterface
    public interface EventProjection {
        void project(AgentRunEvent event);
    }

    /**
     * {@code appendOnce} 的持久化结果。
     *
     * <p>{@code redisFailureHolder} 在所属物理事务提交后由提交后回调写入；
     * 回调尚未执行时读到 {@code null}。调用方没有外层事务时，本方法返回前事务已经提交，
     * 可以直接读取 Redis {@code append} 或 {@code flush} 失败。</p>
     */
    public record PersistOnceOutcome(AgentRunEvent event, boolean inserted,
                                     java.util.concurrent.atomic.AtomicReference<Exception> redisFailureHolder) {
        public Exception redisAppendOrFlushFailure() {
            return redisFailureHolder == null ? null : redisFailureHolder.get();
        }
    }

    @FunctionalInterface
    public interface AppendOnceCommitHook {
        /**
         * 在所属物理事务提交后执行 Redis 追加、条件冲刷与实时发布。
         *
         * @return Redis {@code append} 或 {@code flush} 失败；没有失败返回 {@code null}
         */
        Exception afterCommit(AgentRunEvent event);
    }

    private static final String ARCHIVE_TABLE = "public.alphafrog_agent_run_trace_event";
    private static final String SQL_REGCLASS = "SELECT to_regclass(?)";
    private static final String SQL_COLUMN_META =
            "SELECT column_name, data_type, character_maximum_length "
                    + "FROM information_schema.columns "
                    + "WHERE table_schema = 'public' AND table_name = 'alphafrog_agent_run' "
                    + "AND column_name IN ('trace_incomplete_at', 'trace_incomplete_reason')";

    private final AgentRunMapper runMapper;
    private final AgentRunEventMapper eventMapper;
    private final AgentRunEventArchiveWriter archiveWriter;
    private final PlatformTransactionManager transactionManager;
    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    /** 单事件 payload JSON 最大字符数,超出会被截断为摘要对象 */
    @Value("${agent.event.payload.max-chars:10000}")
    private int payloadMaxChars = 10000;

    /** 截断时保留的预览字符数 */
    @Value("${agent.event.payload.preview-chars:4096}")
    private int payloadPreviewChars = 4096;

    /** 生产注入：归档写入器与数据源齐全，启动时做结构预检。 */
    @Autowired
    public AgentRunEventPersistService(AgentRunMapper runMapper,
                                       AgentRunEventMapper eventMapper,
                                       AgentRunEventArchiveWriter archiveWriter,
                                       PlatformTransactionManager transactionManager,
                                       DataSource dataSource,
                                       ObjectMapper objectMapper) {
        this.runMapper = runMapper;
        this.eventMapper = eventMapper;
        this.archiveWriter = archiveWriter;
        this.transactionManager = transactionManager;
        this.dataSource = dataSource;
        this.objectMapper = objectMapper;
    }

    /**
     * 测试与 13 参数事件服务构造用：没有归档写入器时跳过归档，没有数据源时跳过结构预检。
     */
    public AgentRunEventPersistService(AgentRunMapper runMapper,
                                       AgentRunEventMapper eventMapper,
                                       PlatformTransactionManager transactionManager,
                                       ObjectMapper objectMapper) {
        this(runMapper, eventMapper, null, transactionManager, null, objectMapper);
    }

    @PostConstruct
    void precheckSchema() {
        if (dataSource == null) {
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(SQL_REGCLASS)) {
                statement.setString(1, ARCHIVE_TABLE);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || result.getString(1) == null) {
                        throw new IllegalStateException(
                                "启动结构预检失败：找不到表 public.alphafrog_agent_run_trace_event");
                    }
                }
            }
            boolean foundAt = false;
            boolean foundReason = false;
            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery(SQL_COLUMN_META)) {
                while (result.next()) {
                    String name = result.getString("column_name");
                    String dataType = result.getString("data_type");
                    if ("trace_incomplete_at".equals(name)) {
                        if (!"timestamp with time zone".equals(dataType)) {
                            throw new IllegalStateException(
                                    "启动结构预检失败：trace_incomplete_at 类型必须是 timestamp with time zone，实际是 "
                                            + dataType);
                        }
                        foundAt = true;
                    } else if ("trace_incomplete_reason".equals(name)) {
                        Object maxLength = result.getObject("character_maximum_length");
                        int length = maxLength instanceof Number number ? number.intValue() : -1;
                        if (!"character varying".equals(dataType) || length != 64) {
                            throw new IllegalStateException(
                                    "启动结构预检失败：trace_incomplete_reason 必须是 varchar(64)，实际 data_type="
                                            + dataType + ", character_maximum_length=" + maxLength);
                        }
                        foundReason = true;
                    }
                }
            }
            if (!foundAt || !foundReason) {
                throw new IllegalStateException(
                        "启动结构预检失败：运行表缺少 trace_incomplete_at 或 trace_incomplete_reason");
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("启动结构预检查询失败", failure);
        }
    }

    /**
     * 插入一条现有事件并归档裁剪前文本，提交后执行投影。
     *
     * @param userId          运行发起人
     * @param runId           运行编号
     * @param eventType       事件类型
     * @param rawPayloadJson  裁剪前文本；空或全空白时转为 {@code "{}"}
     * @param seq             已在事务外预留的序号
     * @param projection      提交后投影；回滚时不执行
     */
    public AgentRunEvent persistAppend(String userId,
                                       String runId,
                                       String eventType,
                                       String rawPayloadJson,
                                       int seq,
                                       EventProjection projection) {
        String archivePayload = blankToEmptyObject(rawPayloadJson);
        TransactionTemplate required = requiredTemplate();
        return required.execute(status -> {
            AgentRunEvent event = newEvent(runId, seq, eventType, archivePayload, null);
            eventMapper.insert(event);
            AgentRunEvent canonical = canonicalEvent(runId, seq, eventType);
            archiveInNested(userId, canonical, archivePayload);
            registerAfterCommit(projection, canonical);
            return canonical;
        });
    }

    /**
     * 按去重键幂等插入。影响行数为 1 时归档并注册提交后 Redis 投影；为 0 时只回读已有规范行，
     * 不归档、不注册回调，结果允许为 {@code null}。
     */
    public PersistOnceOutcome persistAppendOnce(String userId,
                                                String runId,
                                                String eventType,
                                                String rawPayloadJson,
                                                int seq,
                                                String dedupeKey,
                                                AppendOnceCommitHook commitHook) {
        String archivePayload = blankToEmptyObject(rawPayloadJson);
        String trimmedKey = dedupeKey.trim();
        TransactionTemplate required = requiredTemplate();
        return required.execute(status -> {
            AgentRunEvent event = newEvent(runId, seq, eventType, archivePayload, trimmedKey);
            int inserted = eventMapper.insertOnce(event);
            if (inserted == 0) {
                AgentRunEvent existing = eventMapper.findByRunIdAndDedupeKey(runId, trimmedKey);
                return new PersistOnceOutcome(existing, false, null);
            }
            AgentRunEvent canonical = canonicalEvent(runId, seq, eventType);
            archiveInNested(userId, canonical, archivePayload);
            java.util.concurrent.atomic.AtomicReference<Exception> redisFailure =
                    new java.util.concurrent.atomic.AtomicReference<>();
            registerAfterCommit(persisted -> {
                if (commitHook != null) {
                    Exception failure = commitHook.afterCommit(persisted);
                    if (failure != null) {
                        redisFailure.set(failure);
                    }
                }
            }, canonical);
            return new PersistOnceOutcome(canonical, true, redisFailure);
        });
    }

    private void archiveInNested(String userId, AgentRunEvent canonical, String archivePayload) {
        if (archiveWriter == null) {
            return;
        }
        TransactionTemplate nested = new TransactionTemplate(transactionManager);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        try {
            nested.execute(status -> {
                archiveWriter.archive(userId, canonical, archivePayload);
                return null;
            });
        } catch (ArchiveStepFailure failure) {
            long failures = ArchiveStepFailure.ARCHIVE_CONFLICT.equals(failure.reasonCode())
                    ? archiveWriter.failureTotal()
                    : archiveWriter.recordFailure();
            Throwable diagnostic = diagnosticCause(failure);
            log.warn("AF_TRACE_EVENT_ARCHIVE event={} runId={} seq={} eventType={} reason={} "
                            + "causeClass={} causeMessage={} failureTotal={} conflictTotal={}",
                    failure.reasonCode(),
                    canonical.getRunId(),
                    canonical.getSeq(),
                    canonical.getEventType(),
                    failure.reasonCode(),
                    diagnostic.getClass().getName(),
                    diagnosticMessage(diagnostic),
                    failures,
                    archiveWriter.conflictTotal());
            int rows = runMapper.markTraceIncomplete(canonical.getRunId(), failure.reasonCode());
            if (rows != 1) {
                throw new IllegalStateException(
                        "轨迹不完整标记写入影响行数不是 1: runId=" + canonical.getRunId()
                                + ", reason=" + failure.reasonCode() + ", rows=" + rows);
            }
        }
    }

    private static Throwable diagnosticCause(ArchiveStepFailure failure) {
        return failure.getCause() == null ? failure : failure.getCause();
    }

    /**
     * 日志用的异常消息：SQL 异常只保留 SQLState 与服务端主消息（带占位符的语句文本），
     * 去掉 Detail 等可能含参数值的部分。
     */
    static String diagnosticMessage(Throwable error) {
        if (error == null) {
            return "";
        }
        if (error instanceof PSQLException psql) {
            String sqlState = psql.getSQLState();
            ServerErrorMessage server = psql.getServerErrorMessage();
            String main = server == null ? stripSqlDetail(psql.getMessage()) : server.getMessage();
            if (main == null || main.isBlank()) {
                main = stripSqlDetail(psql.getMessage());
            }
            return joinSqlState(sqlState, main);
        }
        if (error instanceof SQLException sql) {
            return joinSqlState(sql.getSQLState(), stripSqlDetail(sql.getMessage()));
        }
        return error.getMessage() == null ? "" : error.getMessage();
    }

    private static String joinSqlState(String sqlState, String message) {
        String text = message == null ? "" : message.trim();
        if (sqlState == null || sqlState.isBlank()) {
            return text;
        }
        if (text.isBlank()) {
            return sqlState;
        }
        return sqlState + " " + text;
    }

    private static String stripSqlDetail(String message) {
        if (message == null) {
            return "";
        }
        String text = message;
        int detailAt = indexOfIgnoreCase(text, "Detail:");
        if (detailAt >= 0) {
            text = text.substring(0, detailAt);
        }
        int keyAt = indexOfIgnoreCase(text, "Key (");
        if (keyAt >= 0) {
            text = text.substring(0, keyAt);
        }
        return text.trim();
    }

    private static int indexOfIgnoreCase(String text, String token) {
        return text.toLowerCase().indexOf(token.toLowerCase());
    }

    private void registerAfterCommit(EventProjection projection, AgentRunEvent event) {
        if (projection == null) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            projection.project(event);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                projection.project(event);
            }
        });
    }

    private TransactionTemplate requiredTemplate() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        return template;
    }

    private AgentRunEvent newEvent(String runId, int seq, String eventType,
                                   String archivePayload, String dedupeKey) {
        AgentRunEvent event = new AgentRunEvent();
        event.setRunId(runId);
        event.setSeq(seq);
        event.setEventType(eventType);
        event.setDedupeKey(dedupeKey);
        event.setPayloadJson(normalizePayloadJson(eventType, archivePayload));
        event.setCreatedAt(OffsetDateTime.now());
        return event;
    }

    private AgentRunEvent canonicalEvent(String runId, int seq, String eventType) {
        AgentRunEvent persisted = eventMapper.findByRunIdAndSeq(runId, seq);
        if (persisted == null) {
            throw new IllegalStateException("事件刚落库却读不回来: runId=" + runId
                    + ", eventType=" + eventType + ", seq=" + seq);
        }
        return persisted;
    }

    static String blankToEmptyObject(String payloadJson) {
        return payloadJson == null || payloadJson.isBlank() ? "{}" : payloadJson;
    }

    /**
     * 规范化事件 payload。超过上限时写入截断摘要对象。
     */
    String normalizePayloadJson(String eventType, String payloadJson) {
        String normalized = blankToEmptyObject(payloadJson);
        if (payloadMaxChars <= 0 || normalized.length() <= payloadMaxChars) {
            return normalized;
        }

        int previewChars = payloadPreviewChars <= 0 ? 1024 : payloadPreviewChars;
        previewChars = Math.min(previewChars, payloadMaxChars);
        previewChars = Math.max(previewChars, 128);
        String preview = normalized.substring(0, Math.min(previewChars, normalized.length()));

        Map<String, Object> compact = new HashMap<>();
        compact.put("truncated", true);
        compact.put("event_type", eventType == null ? "" : eventType);
        compact.put("original_size", normalized.length());
        compact.put("max_size", payloadMaxChars);
        compact.put("payload_preview", preview);
        String compactJson = writeJson(compact);
        if (compactJson.length() <= payloadMaxChars) {
            log.warn("Event payload truncated: eventType={}, originalSize={}, maxSize={}",
                    eventType, normalized.length(), payloadMaxChars);
            return compactJson;
        }

        int adjustedPreview = Math.max(64, payloadMaxChars / 4);
        compact.put("payload_preview", normalized.substring(0, Math.min(adjustedPreview, normalized.length())));
        compactJson = writeJson(compact);
        if (compactJson.length() <= payloadMaxChars) {
            log.warn("Event payload truncated with compact preview: eventType={}, originalSize={}, maxSize={}",
                    eventType, normalized.length(), payloadMaxChars);
            return compactJson;
        }

        log.warn("Event payload replaced by minimal marker: eventType={}, originalSize={}, maxSize={}",
                eventType, normalized.length(), payloadMaxChars);
        return "{\"truncated\":true}";
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
