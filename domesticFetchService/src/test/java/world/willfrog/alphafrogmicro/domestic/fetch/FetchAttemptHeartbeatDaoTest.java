package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 执行侧心跳写回 DAO 的测试：正常写回不查事件表；租约过期导致的迟到心跳只补写一条拒绝事件；
 * 普通终态（例如管理员取消）只返回拒绝结果、不写事件；已经写过拒绝事件时不重复写。
 */
class FetchAttemptHeartbeatDaoTest {

    private static final String TASK_UUID = "task-1";
    private static final String ATTEMPT_UUID = "attempt-1";
    private static final String JOB_UUID = "job-1";
    private static final String EVENT_TYPE = "ATTEMPT_RESULT";

    /** 不连数据库的 JdbcTemplate 替身：记录执行的 SQL，按测试配置返回影响行数/尝试行/事件数。 */
    private static final class FakeJdbcTemplate extends JdbcTemplate {
        int heartbeatUpdateRows;
        int insertRows = 1;
        long existingEventCount;
        int insertedEventCount;
        boolean attemptRowExists = true;
        String attemptStatus = "FAILURE";
        String attemptMessage = FetchAttemptHeartbeatDao.LEASE_EXPIRED_SUMMARY;
        String attemptErrorSummary = FetchAttemptHeartbeatDao.LEASE_EXPIRED_SUMMARY;
        Integer attemptNo = 2;

        final List<String> executedSql = new ArrayList<>();
        List<Object> lastUpdateArgs;
        List<Object> lastInsertArgs;
        Object[] lastQueryArgs;
        Object[] lastCountArgs;

        @Override
        public int update(String sql, Object... args) {
            executedSql.add(sql);
            if (sql.startsWith("INSERT INTO alphafrog_admin_fetch_task_event")) {
                lastInsertArgs = List.of(args);
                if (insertRows == 1) {
                    insertedEventCount++;
                }
                return insertRows;
            }
            lastUpdateArgs = new ArrayList<>(List.of(args));
            return heartbeatUpdateRows;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            executedSql.add(sql);
            lastQueryArgs = args;
            if (!attemptRowExists) {
                return List.of();
            }
            ResultSet rs = mock(ResultSet.class);
            try {
                when(rs.getString("attempt_uuid")).thenReturn(ATTEMPT_UUID);
                when(rs.getString("task_uuid")).thenReturn(TASK_UUID);
                when(rs.getString("job_uuid")).thenReturn(JOB_UUID);
                when(rs.getObject("attempt_no")).thenReturn(attemptNo);
                when(rs.getString("status")).thenReturn(attemptStatus);
                when(rs.getString("message")).thenReturn(attemptMessage);
                when(rs.getString("error_summary")).thenReturn(attemptErrorSummary);
                return List.of(rowMapper.mapRow(rs, 0));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            executedSql.add(sql);
            lastCountArgs = args;
            return requiredType.cast(existingEventCount + insertedEventCount);
        }

        boolean insertedEvent() {
            return lastInsertArgs != null;
        }
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now();
    }

    @Test
    void heartbeatUpdatedNormallyDoesNotTouchEventTable() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        jdbc.heartbeatUpdateRows = 1;
        FetchAttemptHeartbeatDao dao = new FetchAttemptHeartbeatDao(jdbc);

        FetchAttemptHeartbeatDao.HeartbeatWriteResult result =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 2, now());

        assertTrue(result.updated());
        assertFalse(jdbc.insertedEvent());
        assertEquals(1, jdbc.executedSql.size(), "只应执行一次心跳条件更新：" + jdbc.executedSql);
        assertTrue(jdbc.executedSql.get(0).contains("SET heartbeat_at"), jdbc.executedSql.get(0));
        assertTrue(jdbc.executedSql.get(0).contains("status IN ('RUNNING', 'CANCELLING')"), jdbc.executedSql.get(0));
    }

    @Test
    void leaseExpiredLateHeartbeatWritesOneRejectionEventWithAuditPayload() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        jdbc.heartbeatUpdateRows = 0;
        jdbc.attemptStatus = "FAILURE";
        jdbc.attemptMessage = FetchAttemptHeartbeatDao.LEASE_EXPIRED_SUMMARY;
        jdbc.attemptErrorSummary = FetchAttemptHeartbeatDao.LEASE_EXPIRED_SUMMARY;
        jdbc.existingEventCount = 0;
        FetchAttemptHeartbeatDao dao = new FetchAttemptHeartbeatDao(jdbc);
        OffsetDateTime heartbeatAt = OffsetDateTime.now();

        FetchAttemptHeartbeatDao.HeartbeatWriteResult result =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 2, heartbeatAt);

        assertFalse(result.updated());
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED, result.reason());
        assertEquals("FAILURE", result.attemptStatus());
        assertEquals(TASK_UUID, result.taskUuid());
        assertEquals(ATTEMPT_UUID, result.attemptUuid());
        assertEquals(2, result.attemptNo());
        assertTrue(result.rejectionEventRecorded(), "租约过期导致的拒绝应记录一条事件");

        assertTrue(jdbc.executedSql.stream().anyMatch(s -> s.contains("FOR UPDATE")),
                "判断拒绝前应对尝试行加行锁：" + jdbc.executedSql);
        assertNotNull(jdbc.lastCountArgs);
        assertEquals(TASK_UUID, jdbc.lastCountArgs[0]);
        assertEquals(2, jdbc.lastCountArgs[1]);
        assertEquals(EVENT_TYPE, jdbc.lastCountArgs[2]);
        assertEquals(ATTEMPT_UUID, jdbc.lastCountArgs[3]);
        assertEquals(FetchAttemptHeartbeatDao.REPORT_TYPE_HEARTBEAT, jdbc.lastCountArgs[4]);
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED, jdbc.lastCountArgs[5]);

        assertTrue(jdbc.insertedEvent(), "应插入一条拒绝事件");
        List<Object> args = jdbc.lastInsertArgs;
        assertEquals(7, args.size(), "事件表插入 7 个参数：" + args);
        assertNotNull(args.get(0));
        assertEquals(JOB_UUID, args.get(1));
        assertEquals(TASK_UUID, args.get(2));
        assertEquals(2, args.get(3));
        assertEquals(EVENT_TYPE, args.get(4));
        JSONObject payload = JSONObject.parseObject(String.valueOf(args.get(5)));
        assertEquals(FetchAttemptHeartbeatDao.REPORT_TYPE_HEARTBEAT, payload.getString("reportType"));
        assertEquals("REJECTED", payload.getString("status"));
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED, payload.getString("reason"));
        assertEquals(ATTEMPT_UUID, payload.getString("attemptUuid"));
        assertEquals(2, payload.getInteger("attemptNo"));
        assertEquals("FAILURE", payload.getString("attemptStatus"));
        assertEquals(heartbeatAt.toInstant().toEpochMilli(), payload.getLongValue("heartbeatAt"));
        assertNotNull(payload.getLong("rejectedAt"));
        assertEquals(FetchAttemptHeartbeatDao.LEASE_EXPIRED_SUMMARY, payload.getString("attemptMessage"));
        assertNotNull(args.get(6));
    }

    @Test
    void leaseExpiredInCancelFlowMatchesByMessageOnly() {
        // 控制面在任务处于 CANCELLING 时把尝试标记为 CANCELLED，只把“心跳超时，租约过期”写在 message
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        jdbc.heartbeatUpdateRows = 0;
        jdbc.attemptStatus = "CANCELLED";
        jdbc.attemptMessage = FetchAttemptHeartbeatDao.LEASE_EXPIRED_SUMMARY;
        jdbc.attemptErrorSummary = null;
        jdbc.existingEventCount = 0;
        FetchAttemptHeartbeatDao dao = new FetchAttemptHeartbeatDao(jdbc);

        FetchAttemptHeartbeatDao.HeartbeatWriteResult result =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 2, now());

        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED, result.reason());
        assertTrue(result.rejectionEventRecorded());
        JSONObject payload = JSONObject.parseObject(String.valueOf(jdbc.lastInsertArgs.get(5)));
        assertEquals("CANCELLED", payload.getString("attemptStatus"));
    }

    @Test
    void repeatedLateHeartbeatDoesNotDuplicateRejectionEvent() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        jdbc.heartbeatUpdateRows = 0;
        jdbc.existingEventCount = 0;
        FetchAttemptHeartbeatDao dao = new FetchAttemptHeartbeatDao(jdbc);

        FetchAttemptHeartbeatDao.HeartbeatWriteResult first =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 2, now());
        FetchAttemptHeartbeatDao.HeartbeatWriteResult second =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 2, now());

        assertFalse(first.updated());
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED, first.reason());
        assertTrue(first.rejectionEventRecorded(), "第一次迟到心跳应写入一条拒绝事件");
        assertFalse(second.updated());
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED, second.reason());
        assertFalse(second.rejectionEventRecorded(), "已有同尝试同原因的拒绝事件时不能重复插入");
        assertEquals(1, jdbc.insertedEventCount, "重复迟到心跳只能落一条拒绝事件，实际插入次数=" + jdbc.insertedEventCount);
    }

    @Test
    void writeHeartbeatOrRejectIsTransactionalForRowLockAndOnceGuard() throws Exception {
        // 行锁（FOR UPDATE）和查重插入必须在同一事务里才能保证并发下只写一条拒绝事件
        assertNotNull(FetchAttemptHeartbeatDao.class
                .getMethod("writeHeartbeatOrReject", String.class, String.class, Integer.class, OffsetDateTime.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class),
                "writeHeartbeatOrReject 必须标注 @Transactional");
    }

    @Test
    void nonLeaseExpiredTerminalAttemptRejectsWithoutWritingEvent() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        jdbc.heartbeatUpdateRows = 0;
        jdbc.attemptStatus = "CANCELLED";
        jdbc.attemptMessage = "Cancelled";
        jdbc.attemptErrorSummary = null;
        FetchAttemptHeartbeatDao dao = new FetchAttemptHeartbeatDao(jdbc);

        FetchAttemptHeartbeatDao.HeartbeatWriteResult result =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 2, now());

        assertFalse(result.updated());
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_ATTEMPT_TERMINAL, result.reason());
        assertEquals("CANCELLED", result.attemptStatus());
        assertFalse(result.rejectionEventRecorded());
        assertFalse(jdbc.insertedEvent(), "普通终态导致的迟到心跳只记日志，不写事件");
        assertEquals(2, jdbc.executedSql.size(), "只应有条件更新 + 查尝试行两条 SQL：" + jdbc.executedSql);
    }

    @Test
    void missingAttemptRejectsWithNotFoundReasonAndNoEvent() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        jdbc.heartbeatUpdateRows = 0;
        jdbc.attemptRowExists = false;
        FetchAttemptHeartbeatDao dao = new FetchAttemptHeartbeatDao(jdbc);

        FetchAttemptHeartbeatDao.HeartbeatWriteResult result =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 3, now());

        assertFalse(result.updated());
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_ATTEMPT_NOT_FOUND, result.reason());
        assertNull(result.attemptStatus());
        assertEquals(TASK_UUID, result.taskUuid());
        assertEquals(3, result.attemptNo());
        assertFalse(result.rejectionEventRecorded());
        assertFalse(jdbc.insertedEvent());
    }

    @Test
    void activeStateConflictRejectsWithoutWritingEvent() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        jdbc.heartbeatUpdateRows = 0;
        jdbc.attemptStatus = "RUNNING";
        jdbc.attemptMessage = null;
        jdbc.attemptErrorSummary = null;
        FetchAttemptHeartbeatDao dao = new FetchAttemptHeartbeatDao(jdbc);

        FetchAttemptHeartbeatDao.HeartbeatWriteResult result =
                dao.writeHeartbeatOrReject(TASK_UUID, ATTEMPT_UUID, 2, now());

        assertFalse(result.updated());
        assertEquals(FetchAttemptHeartbeatDao.REJECT_REASON_STATE_CONFLICT, result.reason());
        assertEquals("RUNNING", result.attemptStatus());
        assertFalse(result.rejectionEventRecorded());
        assertFalse(jdbc.insertedEvent());
    }
}
