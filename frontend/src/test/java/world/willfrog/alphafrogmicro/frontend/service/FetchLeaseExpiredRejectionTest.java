package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskEventDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTaskEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 阻塞项 3 控制面部分：租约过期后收到迟到 started/结果消息时写拒绝事件并补全日志字段。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>只有尝试已经是租约过期终态（status 为终态，且 message 或 error_summary 等于固定文案
 *       {@value FetchControlService#LEASE_EXPIRED_SUMMARY}）才写拒绝事件；普通取消/失败终态不写；</li>
 *   <li>拒绝事件沿用 {@code ATTEMPT_RESULT} 事件类型，payload 带 reportType（started/result）、
 *       status=REJECTED、reason=lease_expired、attemptUuid、attemptNo、attemptStatus、rejectedAt 等；</li>
 *   <li>同任务、同尝试、同 reportType、同 reason 只写一条；</li>
 *   <li>日志带 taskUuid、attemptUuid、attemptNo、reason 四个字段。</li>
 * </ul>
 */
class FetchLeaseExpiredRejectionTest {

    private static final String JOB_UUID = "job-lease";
    private static final String TASK_UUID = "task-lease";
    private static final String ATTEMPT_UUID = "attempt-lease-1";

    /** 内存版事件表：支持插入、查询以及按 payload 字段统计拒绝事件（模拟 DB 去重查询）。 */
    private static final class RecordingEventDao implements AdminFetchTaskEventDao {
        final List<AdminFetchTaskEvent> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public int insert(AdminFetchTaskEvent event) {
            events.add(event);
            return 1;
        }

        @Override
        public AdminFetchTaskEvent getByEventId(String eventId) {
            synchronized (events) {
                return events.stream().filter(e -> eventId.equals(e.getEventId())).findFirst().orElse(null);
            }
        }

        @Override
        public List<AdminFetchTaskEvent> listByTaskUuid(String taskUuid, int limit) {
            synchronized (events) {
                List<AdminFetchTaskEvent> out = new ArrayList<>();
                for (AdminFetchTaskEvent e : events) {
                    if (taskUuid.equals(e.getTaskUuid()) && out.size() < limit) {
                        out.add(e);
                    }
                }
                return out;
            }
        }

        @Override
        public List<AdminFetchTaskEvent> listByJobUuid(String jobUuid, int limit) {
            synchronized (events) {
                List<AdminFetchTaskEvent> out = new ArrayList<>();
                for (AdminFetchTaskEvent e : events) {
                    if (jobUuid.equals(e.getJobUuid()) && out.size() < limit) {
                        out.add(e);
                    }
                }
                return out;
            }
        }

        @Override
        public AdminFetchTaskEvent findLatestByJobUuidAndType(String jobUuid, String eventType) {
            synchronized (events) {
                AdminFetchTaskEvent found = null;
                for (AdminFetchTaskEvent e : events) {
                    if (jobUuid.equals(e.getJobUuid()) && eventType.equals(e.getEventType())) {
                        found = e;
                    }
                }
                return found;
            }
        }

        @Override
        public int deleteByJobUuid(String jobUuid) {
            return 0;
        }

        @Override
        public int countRejectionEvent(String taskUuid, String attemptUuid, String reportType, String reason) {
            int count = 0;
            synchronized (events) {
                for (AdminFetchTaskEvent e : events) {
                    if (!"ATTEMPT_RESULT".equals(e.getEventType()) || !taskUuid.equals(e.getTaskUuid())
                            || e.getPayload() == null) {
                        continue;
                    }
                    JSONObject p = JSON.parseObject(e.getPayload());
                    if (p != null
                            && attemptUuid.equals(p.getString("attemptUuid"))
                            && reportType.equals(p.getString("reportType"))
                            && reason.equals(p.getString("reason"))) {
                        count++;
                    }
                }
            }
            return count;
        }
    }

    private static final class Fixture {
        final RecordingEventDao eventDao = new RecordingEventDao();
        final AdminFetchJobDao jobDao = mock(AdminFetchJobDao.class);
        final AdminFetchTaskDao taskDao = mock(AdminFetchTaskDao.class);
        final AdminFetchAttemptDao attemptDao = mock(AdminFetchAttemptDao.class);
        final FetchTaskStatusService statusService = mock(FetchTaskStatusService.class);
        final AdminFetchJob job;
        final AdminFetchTask task;
        final AdminFetchAttempt attempt;
        final FetchControlService service;

        Fixture(String attemptStatus, String attemptMessage, String attemptErrorSummary, String taskStatus) {
            job = FetchControlTestSupport.job(JOB_UUID, "RUNNING");
            task = FetchControlTestSupport.task(1L, TASK_UUID, JOB_UUID, taskStatus);
            attempt = FetchControlTestSupport.attempt(ATTEMPT_UUID, TASK_UUID, JOB_UUID, 1, attemptStatus);
            attempt.setMessage(attemptMessage);
            attempt.setErrorSummary(attemptErrorSummary);
            attempt.setStartedAt(java.time.OffsetDateTime.now().minusSeconds(60));
            when(jobDao.getByJobUuid(JOB_UUID)).thenReturn(job);
            when(jobDao.getByJobUuidForUpdate(JOB_UUID)).thenReturn(job);
            when(taskDao.getByTaskUuid(TASK_UUID)).thenReturn(task);
            when(taskDao.getByTaskUuidForUpdate(TASK_UUID)).thenReturn(task);
            when(attemptDao.getByAttemptUuid(ATTEMPT_UUID)).thenReturn(attempt);
            // 迟到结果场景：尝试已是终态，带原状态条件的更新影响 0 行
            when(attemptDao.markTerminal(anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), anyList())).thenReturn(0);
            when(attemptDao.markStarted(anyString(), any(), any())).thenReturn(0);
            AdminFetchConfig config = FetchControlTestSupport.configMock();
            service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, eventDao, new FetchEventRecorder(eventDao),
                    mock(AdminFetchJobCounterService.class), new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(new ArrayList<>()), FetchControlTestSupport.rabbitConfig(),
                    mock(FetchTaskClaimDao.class), statusService, FetchControlTestSupport.auditMock(),
                    new FetchControlTestSupport.NoopTxManager(), Runnable::run, Runnable::run,
                    FetchControlTestSupport.schedulerMock());
        }
    }

    private static JSONObject startedPayload() {
        JSONObject payload = new JSONObject();
        payload.put("event", "started");
        payload.put("attempt_uuid", ATTEMPT_UUID);
        payload.put("task_uuid", TASK_UUID);
        payload.put("heartbeat_at", System.currentTimeMillis());
        payload.put("lease_expires_at", System.currentTimeMillis() + 30_000);
        return payload;
    }

    private static JSONObject resultPayload(String status) {
        JSONObject payload = new JSONObject();
        payload.put("attempt_uuid", ATTEMPT_UUID);
        payload.put("attempt_no", 1);
        payload.put("task_uuid", TASK_UUID);
        payload.put("job_uuid", JOB_UUID);
        payload.put("status", status);
        payload.put("fetched_items_count", 0);
        payload.put("completion_status", "NONE");
        return payload;
    }

    @Test
    void leaseExpiredLateStartedWritesOneRejectionEventAndRepeatedMessageDoesNotDuplicate() {
        Fixture f = new Fixture("FAILURE", FetchControlService.LEASE_EXPIRED_SUMMARY,
                FetchControlService.LEASE_EXPIRED_SUMMARY, "FAILURE");

        f.service.recordAttemptStarted(startedPayload());
        f.service.recordAttemptStarted(startedPayload());

        assertEquals(1, f.eventDao.events.size(), "租约过期迟到 started 只写一条拒绝事件，重复消息不重复写");
        AdminFetchTaskEvent event = f.eventDao.events.get(0);
        assertEquals("ATTEMPT_RESULT", event.getEventType());
        assertEquals(TASK_UUID, event.getTaskUuid());
        assertEquals(JOB_UUID, event.getJobUuid());
        assertEquals(1, event.getAttemptNo());
        JSONObject payload = JSON.parseObject(event.getPayload());
        assertNotNull(payload);
        assertEquals("started", payload.getString("reportType"));
        assertEquals("REJECTED", payload.getString("status"));
        assertEquals("lease_expired", payload.getString("reason"));
        assertEquals(ATTEMPT_UUID, payload.getString("attemptUuid"));
        assertEquals(1, payload.getIntValue("attemptNo"));
        assertEquals("FAILURE", payload.getString("attemptStatus"));
        assertNotNull(payload.get("rejectedAt"));
        assertNotNull(payload.get("heartbeatAt"));
        assertNotNull(payload.get("leaseExpiresAt"));
        // 任务/尝试状态不变，也不写 STARTED/STATUS_CHANGED 事件
        assertEquals("FAILURE", f.attempt.getStatus());
        assertEquals("FAILURE", f.task.getStatus());
    }

    @Test
    void ordinaryLateStartedWritesNoEvent() {
        Fixture f = new Fixture("FAILURE", "普通失败", "普通失败", "FAILURE");

        f.service.recordAttemptStarted(startedPayload());

        assertTrue(f.eventDao.events.isEmpty(), "普通迟到 started 只记日志，不写拒绝事件");
        assertEquals("FAILURE", f.attempt.getStatus());
    }

    @Test
    void leaseExpiredLateResultWritesOneRejectionEventAndLogsRequiredFields() {
        Fixture f = new Fixture("FAILURE", FetchControlService.LEASE_EXPIRED_SUMMARY,
                FetchControlService.LEASE_EXPIRED_SUMMARY, "FAILURE");
        Logger logger = (Logger) LoggerFactory.getLogger(FetchControlService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            f.service.recordAttemptResult(resultPayload("success"));
            f.service.recordAttemptResult(resultPayload("success"));
        } finally {
            logger.detachAppender(appender);
        }

        assertEquals(1, f.eventDao.events.size(), "租约过期迟到结果只写一条拒绝事件，重复消息不重复写");
        AdminFetchTaskEvent event = f.eventDao.events.get(0);
        assertEquals("ATTEMPT_RESULT", event.getEventType());
        assertEquals(TASK_UUID, event.getTaskUuid());
        JSONObject payload = JSON.parseObject(event.getPayload());
        assertNotNull(payload);
        assertEquals("result", payload.getString("reportType"));
        assertEquals("REJECTED", payload.getString("status"));
        assertEquals("lease_expired", payload.getString("reason"));
        assertEquals(ATTEMPT_UUID, payload.getString("attemptUuid"));
        assertEquals(1, payload.getIntValue("attemptNo"));
        assertEquals("FAILURE", payload.getString("attemptStatus"));
        assertEquals("SUCCESS", payload.getString("reportedStatus"));
        assertNotNull(payload.get("rejectedAt"));

        // 日志必须带 taskUuid、attemptUuid、attemptNo、reason 四个字段
        boolean found = false;
        for (ILoggingEvent logEvent : appender.list) {
            String msg = logEvent.getFormattedMessage();
            if (msg.contains("taskUuid=" + TASK_UUID)
                    && msg.contains("attemptUuid=" + ATTEMPT_UUID)
                    && msg.contains("attemptNo=1")
                    && msg.contains("reason=lease_expired")) {
                found = true;
                break;
            }
        }
        assertTrue(found, "租约过期迟到结果日志应包含 taskUuid/attemptUuid/attemptNo/reason 字段");
        assertEquals("FAILURE", f.task.getStatus());
        assertEquals("FAILURE", f.attempt.getStatus());
    }

    @Test
    void ordinaryLateResultWritesNoEventAndLogsFourFields() {
        Fixture f = new Fixture("SUCCESS", null, null, "SUCCESS");
        Logger logger = (Logger) LoggerFactory.getLogger(FetchControlService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            f.service.recordAttemptResult(resultPayload("success"));
        } finally {
            logger.detachAppender(appender);
        }

        assertTrue(f.eventDao.events.isEmpty(), "普通迟到结果只记日志，不写拒绝事件");
        boolean found = false;
        for (ILoggingEvent logEvent : appender.list) {
            String msg = logEvent.getFormattedMessage();
            if (msg.contains("taskUuid=" + TASK_UUID)
                    && msg.contains("attemptUuid=" + ATTEMPT_UUID)
                    && msg.contains("attemptNo=1")
                    && msg.contains("reason=")) {
                found = true;
                break;
            }
        }
        assertTrue(found, "普通迟到结果日志也应包含 taskUuid/attemptUuid/attemptNo/reason 字段");
    }
}
