package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSON;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 执行侧直接操作主库 {@code alphafrog_admin_fetch_attempt} 与事件表
 * {@code alphafrog_admin_fetch_task_event} 的最小 DAO（使用 JdbcTemplate）。
 * <p>做三件事：领取尝试时 PENDING→RUNNING（带状态条件，影响 0 行说明已被取消或换新尝试）；
 * 定期把最近心跳时间写回尝试行（条件：仍处于 RUNNING/CANCELLING）；当心跳写回被拒绝
 * 且尝试是因为“租约过期”被控制面置为终态时，补写一条拒绝事件。
 * 普通终态落库仍由控制面（frontend）消费结果消息后完成，执行侧不直接写终态。</p>
 */
@Repository
public class FetchAttemptHeartbeatDao {

    /**
     * 控制面 {@code FetchControlService#scanStaleRunningLeases} 在租约过期时写入尝试行的
     * message / error_summary 文本。执行侧据此判断“这次迟到心跳被拒是因为租约已过期”。
     * 两处必须保持一致；控制面目前没有单独的租约过期标记列或错误码可用。
     */
    public static final String LEASE_EXPIRED_SUMMARY = "心跳超时，租约过期";

    /** 拒绝原因：租约已过期（控制面已把尝试置为终态）。 */
    public static final String REJECT_REASON_LEASE_EXPIRED = "lease_expired";
    /** 拒绝原因：尝试已是其他原因的终态（例如已被管理员取消、已成功等）。 */
    public static final String REJECT_REASON_ATTEMPT_TERMINAL = "attempt_terminal";
    /** 拒绝原因：尝试行不存在。 */
    public static final String REJECT_REASON_ATTEMPT_NOT_FOUND = "attempt_not_found";
    /** 拒绝原因：尝试行仍是非终态但条件更新没命中（极端并发状态变化，稍后重试即可）。 */
    public static final String REJECT_REASON_STATE_CONFLICT = "heartbeat_state_conflict";

    /** 拒绝事件 payload 里的上报类型：迟到心跳。 */
    public static final String REPORT_TYPE_HEARTBEAT = "heartbeat";

    private static final String SQL_MARK_STARTED =
            "UPDATE alphafrog_admin_fetch_attempt " +
            "SET status = 'RUNNING', " +
            "    started_at = COALESCE(started_at, ?), " +
            "    heartbeat_at = COALESCE(heartbeat_at, ?), " +
            "    updated_at = ? " +
            "WHERE attempt_uuid = ? AND status = 'PENDING'";

    private static final String SQL_UPDATE_HEARTBEAT =
            "UPDATE alphafrog_admin_fetch_attempt " +
            "SET heartbeat_at = ?, updated_at = ? " +
            "WHERE attempt_uuid = ? AND status IN ('RUNNING', 'CANCELLING')";

    /** 锁住尝试行再判断状态，避免多个线程/实例同时写重复的拒绝事件。 */
    private static final String SQL_SELECT_ATTEMPT_FOR_UPDATE =
            "SELECT attempt_uuid, task_uuid, job_uuid, attempt_no, status, message, error_summary " +
            "FROM alphafrog_admin_fetch_attempt WHERE attempt_uuid = ? FOR UPDATE";

    /** 同一尝试是否已经写过“租约过期导致迟到心跳被拒绝”的事件。 */
    private static final String SQL_COUNT_LATE_HEARTBEAT_REJECTION_EVENT =
            "SELECT COUNT(*) FROM alphafrog_admin_fetch_task_event " +
            "WHERE task_uuid = ? AND attempt_no = ? AND event_type = ? " +
            "  AND payload->>'attemptUuid' = ? AND payload->>'reportType' = ? AND payload->>'reason' = ?";

    private static final String SQL_INSERT_REJECTION_EVENT =
            "INSERT INTO alphafrog_admin_fetch_task_event " +
            "(event_id, job_uuid, task_uuid, attempt_no, event_type, payload, actor, created_at) " +
            "VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), NULL, ?)";

    private final JdbcTemplate jdbcTemplate;

    public FetchAttemptHeartbeatDao(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 条件更新尝试行 PENDING → RUNNING，同时补齐 started_at/heartbeat_at。
     *
     * @return 影响行数；0 表示尝试已被取消或换成了新尝试，调用方不应继续执行
     */
    public int markStarted(String attemptUuid, OffsetDateTime now) {
        Timestamp ts = Timestamp.from(now.toInstant());
        return jdbcTemplate.update(SQL_MARK_STARTED, ts, ts, ts, attemptUuid);
    }

    /**
     * 写回心跳时间：仅当尝试仍为 RUNNING 或 CANCELLING 时更新。
     *
     * @return 影响行数（失败时由调用方只记日志，不影响执行）
     */
    public int updateHeartbeat(String attemptUuid, OffsetDateTime heartbeatAt) {
        Timestamp ts = Timestamp.from(heartbeatAt.toInstant());
        return jdbcTemplate.update(SQL_UPDATE_HEARTBEAT, ts, ts, attemptUuid);
    }

    /**
     * 写回心跳时间；影响 0 行时查明被拒原因，若尝试是因为租约过期被控制面置为终态，
     * 则在同一事务里补写一条 {@link FetchTaskEventType#ATTEMPT_RESULT} 拒绝事件（只写一次）。
     *
     * <p>并发安全：方法在事务内执行，心跳更新影响 0 行后先对尝试行加 {@code FOR UPDATE} 行锁，
     * 再查询事件表是否已有同一尝试、同一原因的拒绝事件；已有则不再插入。这样重复的迟到心跳
     * 或多个实例同时写回都只会留下一条拒绝事件。事件类型沿用现有十个类型，不新增枚举值。</p>
     *
     * <p>普通原因（尝试已被取消/成功/其他终态、尝试不存在等）只返回拒绝结果，不写事件；
     * 调用方按统一字段记录日志即可。</p>
     *
     * @param taskUuid    调用方记录的任务编号（尝试行存在时以数据库里的 task_uuid 为准）
     * @param attemptUuid 尝试编号
     * @param attemptNo   调用方记录的尝试序号（尝试行存在时以数据库里的 attempt_no 为准）
     * @param heartbeatAt 这次迟到心跳的时间
     * @return 写回结果；{@link HeartbeatWriteResult#updated()} 为 true 表示正常写入
     */
    @Transactional
    public HeartbeatWriteResult writeHeartbeatOrReject(String taskUuid,
                                                       String attemptUuid,
                                                       Integer attemptNo,
                                                       OffsetDateTime heartbeatAt) {
        if (attemptUuid == null || attemptUuid.isBlank()) {
            return HeartbeatWriteResult.rejected(taskUuid, attemptUuid, attemptNo,
                    REJECT_REASON_ATTEMPT_NOT_FOUND, null, false);
        }
        Timestamp ts = Timestamp.from(heartbeatAt.toInstant());
        int rows = jdbcTemplate.update(SQL_UPDATE_HEARTBEAT, ts, ts, attemptUuid);
        if (rows > 0) {
            return HeartbeatWriteResult.updated(taskUuid, attemptUuid, attemptNo);
        }

        AttemptState state = loadAttemptStateForUpdate(attemptUuid);
        if (state == null) {
            return HeartbeatWriteResult.rejected(taskUuid, attemptUuid, attemptNo,
                    REJECT_REASON_ATTEMPT_NOT_FOUND, null, false);
        }
        String effectiveTaskUuid = state.taskUuid() != null ? state.taskUuid() : taskUuid;
        Integer effectiveAttemptNo = state.attemptNo() != null ? state.attemptNo() : attemptNo;
        boolean leaseExpired = isLeaseExpiredRejection(state);
        String reason;
        if (leaseExpired) {
            reason = REJECT_REASON_LEASE_EXPIRED;
        } else if (isTerminalStatus(state.status())) {
            reason = REJECT_REASON_ATTEMPT_TERMINAL;
        } else {
            reason = REJECT_REASON_STATE_CONFLICT;
        }
        boolean recorded = false;
        if (leaseExpired) {
            recorded = recordLateHeartbeatRejectionOnce(state, attemptUuid, heartbeatAt);
        }
        return HeartbeatWriteResult.rejected(effectiveTaskUuid, attemptUuid, effectiveAttemptNo,
                reason, state.status(), recorded);
    }

    private AttemptState loadAttemptStateForUpdate(String attemptUuid) {
        List<AttemptState> rows = jdbcTemplate.query(SQL_SELECT_ATTEMPT_FOR_UPDATE,
                (rs, rowNum) -> new AttemptState(
                        rs.getString("attempt_uuid"),
                        rs.getString("task_uuid"),
                        rs.getString("job_uuid"),
                        (Integer) rs.getObject("attempt_no"),
                        rs.getString("status"),
                        rs.getString("message"),
                        rs.getString("error_summary")),
                attemptUuid);
        return rows == null || rows.isEmpty() ? null : rows.get(0);
    }

    private boolean recordLateHeartbeatRejectionOnce(AttemptState state,
                                                     String attemptUuid,
                                                     OffsetDateTime heartbeatAt) {
        if (state.taskUuid() == null || state.taskUuid().isBlank() || state.attemptNo() == null) {
            return false;
        }
        String eventType = FetchTaskEventType.ATTEMPT_RESULT.name();
        Long existing = jdbcTemplate.queryForObject(SQL_COUNT_LATE_HEARTBEAT_REJECTION_EVENT, Long.class,
                state.taskUuid(), state.attemptNo(), eventType,
                attemptUuid, REPORT_TYPE_HEARTBEAT, REJECT_REASON_LEASE_EXPIRED);
        if (existing != null && existing > 0) {
            return false;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reportType", REPORT_TYPE_HEARTBEAT);
        payload.put("status", "REJECTED");
        payload.put("reason", REJECT_REASON_LEASE_EXPIRED);
        payload.put("attemptUuid", attemptUuid);
        payload.put("attemptNo", state.attemptNo());
        payload.put("attemptStatus", state.status());
        payload.put("heartbeatAt", heartbeatAt.toInstant().toEpochMilli());
        payload.put("rejectedAt", System.currentTimeMillis());
        if (state.message() != null) {
            payload.put("attemptMessage", state.message());
        }
        OffsetDateTime now = OffsetDateTime.now();
        int inserted = jdbcTemplate.update(SQL_INSERT_REJECTION_EVENT,
                UUID.randomUUID().toString(),
                state.jobUuid(),
                state.taskUuid(),
                state.attemptNo(),
                eventType,
                JSON.toJSONString(payload),
                Timestamp.from(now.toInstant()));
        return inserted == 1;
    }

    private static boolean isLeaseExpiredRejection(AttemptState state) {
        if (!isTerminalStatus(state.status())) {
            return false;
        }
        return LEASE_EXPIRED_SUMMARY.equals(state.message())
                || LEASE_EXPIRED_SUMMARY.equals(state.errorSummary());
    }

    private static boolean isTerminalStatus(String status) {
        return "SUCCESS".equals(status) || "FAILURE".equals(status)
                || "CANCELLED".equals(status) || "TIMEOUT".equals(status);
    }

    private record AttemptState(String attemptUuid,
                                String taskUuid,
                                String jobUuid,
                                Integer attemptNo,
                                String status,
                                String message,
                                String errorSummary) {
    }

    /**
     * 心跳写回结果。
     *
     * @param updated                  true 表示心跳正常写入尝试行
     * @param taskUuid                 任务编号（以数据库尝试行为准，查不到时用调用方传入值）
     * @param attemptUuid              尝试编号
     * @param attemptNo                第几次尝试（以数据库尝试行为准，查不到时用调用方传入值）
     * @param reason                   被拒原因；updated=true 时为 null
     * @param attemptStatus            被拒时尝试行当前状态；查不到尝试行时为 null
     * @param rejectionEventRecorded   true 表示本次调用真正插入了一条租约过期拒绝事件
     */
    public record HeartbeatWriteResult(boolean updated,
                                       String taskUuid,
                                       String attemptUuid,
                                       Integer attemptNo,
                                       String reason,
                                       String attemptStatus,
                                       boolean rejectionEventRecorded) {

        public static HeartbeatWriteResult updated(String taskUuid, String attemptUuid, Integer attemptNo) {
            return new HeartbeatWriteResult(true, taskUuid, attemptUuid, attemptNo, null, null, false);
        }

        public static HeartbeatWriteResult rejected(String taskUuid,
                                                    String attemptUuid,
                                                    Integer attemptNo,
                                                    String reason,
                                                    String attemptStatus,
                                                    boolean rejectionEventRecorded) {
            return new HeartbeatWriteResult(false, taskUuid, attemptUuid, attemptNo,
                    reason, attemptStatus, rejectionEventRecorded);
        }
    }
}
