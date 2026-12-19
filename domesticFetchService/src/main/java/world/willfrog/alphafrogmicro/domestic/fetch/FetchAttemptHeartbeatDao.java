package world.willfrog.alphafrogmicro.domestic.fetch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.OffsetDateTime;

/**
 * 执行侧直接操作主库 {@code alphafrog_admin_fetch_attempt} 的最小 DAO（使用 JdbcTemplate）。
 * <p>只做两件事：领取尝试时 PENDING→RUNNING（带状态条件，影响 0 行说明已被取消或换新尝试），
 * 以及定期把最近心跳时间写回尝试行（条件：仍处于 RUNNING/CANCELLING）。
 * 终态落库由控制面（frontend）消费结果消息后完成，执行侧不直接写终态。</p>
 */
@Repository
public class FetchAttemptHeartbeatDao {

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
}
