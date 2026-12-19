package world.willfrog.alphafrogmicro.domestic.fetch;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagAnnouncementFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagResearchReportFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.tiingo.TiingoUsMarketFetchJob;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.OffsetDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证执行侧维护线程写回心跳时的行为（阻塞项 3 执行侧）：
 * <ul>
 *   <li>心跳正常写回时更新本地 lastHeartbeatAt，不记录拒绝日志；</li>
 *   <li>心跳写回被拒（例如租约已过期、尝试已被控制面置为终态）时保留本地心跳时间不变，
 *       并记录包含 taskUuid、attemptUuid、attemptNo、被拒原因、尝试状态与是否记录事件的日志。</li>
 * </ul>
 * 真实事件表写入与去重由 {@link FetchAttemptHeartbeatDaoTest} 覆盖。
 */
class FetchTopicConsumerHeartbeatTest {

    private static final String TASK_UUID = "task-1";
    private static final String ATTEMPT_UUID = "attempt-1";
    private static final Integer ATTEMPT_NO = 2;
    private static final String RUN_KEY = "run-attempt-1";

    private static FetchTopicConsumer newConsumer(FetchAttemptHeartbeatDao attemptDao) {
        return new FetchTopicConsumer(
                mock(DomesticIndexFetchServiceImpl.class),
                mock(DomesticFundFetchServiceImpl.class),
                mock(DomesticStockFetchServiceImpl.class),
                mock(DomesticTradeCalendarFetchService.class),
                mock(RagAnnouncementFetchJob.class),
                mock(RagResearchReportFetchJob.class),
                mock(TiingoUsMarketFetchJob.class),
                mock(RabbitTemplate.class),
                mock(FetchTaskParamResolver.class),
                mock(TushareRequestTraceService.class),
                mock(FetchTaskLeaseManager.class),
                attemptDao,
                FetchTestSupport.configReturning(AdminFetchSettings.DEFAULT));
    }

    private static Object newRunningTask(FetchTaskContext ctx) throws Exception {
        Class<?> runningTaskClass = Class.forName(
                "world.willfrog.alphafrogmicro.domestic.fetch.FetchTopicConsumer$RunningTask");
        Constructor<?> ctor = runningTaskClass.getDeclaredConstructor(
                String.class, String.class, Integer.class, boolean.class, String.class);
        ctor.setAccessible(true);
        Object run = ctor.newInstance(TASK_UUID, ATTEMPT_UUID, ATTEMPT_NO, false, RUN_KEY);
        setField(run, "started", true);
        setField(run, "context", ctx);
        setField(run, "nextCancelPollAt", Long.MAX_VALUE);
        setField(run, "nextLeaseRenewAt", Long.MAX_VALUE);
        setField(run, "nextHeartbeatAt", 0L);
        return run;
    }

    private static FetchTaskContext mockContext() {
        FetchTaskContext ctx = mock(FetchTaskContext.class);
        when(ctx.isRuntimeExceeded()).thenReturn(false);
        when(ctx.getElapsedMillis()).thenReturn(0L);
        when(ctx.getLimits()).thenReturn(FetchTestSupport.limits(1800, 1000, 200000, 2, 5242880, 8000));
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runningRunStates(FetchTopicConsumer consumer) throws Exception {
        Field field = FetchTopicConsumer.class.getDeclaredField("runningRunStates");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(consumer);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void invokeMaintenanceTick(FetchTopicConsumer consumer) throws Exception {
        Method method = FetchTopicConsumer.class.getDeclaredMethod("maintenanceTick");
        method.setAccessible(true);
        method.invoke(consumer);
    }

    @Test
    void rejectedHeartbeatLogsTaskAttemptNoReasonAndDoesNotUpdateLocalHeartbeat() throws Exception {
        FetchAttemptHeartbeatDao attemptDao = mock(FetchAttemptHeartbeatDao.class);
        when(attemptDao.writeHeartbeatOrReject(eq(TASK_UUID), eq(ATTEMPT_UUID), eq(ATTEMPT_NO), any(OffsetDateTime.class)))
                .thenReturn(FetchAttemptHeartbeatDao.HeartbeatWriteResult.rejected(
                        TASK_UUID, ATTEMPT_UUID, ATTEMPT_NO,
                        FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED, "FAILURE", true));
        FetchTopicConsumer consumer = newConsumer(attemptDao);
        Object run = newRunningTask(mockContext());
        Map<String, Object> states = runningRunStates(consumer);
        states.put(RUN_KEY, run);

        Logger logger = (Logger) LoggerFactory.getLogger(FetchTopicConsumer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            invokeMaintenanceTick(consumer);
        } finally {
            logger.detachAppender(appender);
            states.remove(RUN_KEY);
        }

        verify(attemptDao).writeHeartbeatOrReject(eq(TASK_UUID), eq(ATTEMPT_UUID), eq(ATTEMPT_NO), any(OffsetDateTime.class));
        assertEquals(0L, (Long) getField(run, "lastHeartbeatAt"), "心跳被拒时不能把本地心跳时间更新成成功时间");

        ILoggingEvent rejection = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .filter(event -> event.getFormattedMessage().contains("心跳写回被拒绝"))
                .findFirst().orElse(null);
        assertTrue(rejection != null, "应记录心跳写回被拒绝的 WARN 日志，实际日志=" + appender.list);
        String msg = rejection.getFormattedMessage();
        assertTrue(msg.contains("taskUuid=" + TASK_UUID), msg);
        assertTrue(msg.contains("attemptUuid=" + ATTEMPT_UUID), msg);
        assertTrue(msg.contains("attemptNo=" + ATTEMPT_NO), msg);
        assertTrue(msg.contains("reason=" + FetchAttemptHeartbeatDao.REJECT_REASON_LEASE_EXPIRED), msg);
        assertTrue(msg.contains("attemptStatus=FAILURE"), msg);
        assertTrue(msg.contains("rejectionEventRecorded=true"), msg);
    }

    @Test
    void acceptedHeartbeatUpdatesLocalHeartbeatWithoutRejectionLog() throws Exception {
        FetchAttemptHeartbeatDao attemptDao = mock(FetchAttemptHeartbeatDao.class);
        when(attemptDao.writeHeartbeatOrReject(eq(TASK_UUID), eq(ATTEMPT_UUID), eq(ATTEMPT_NO), any(OffsetDateTime.class)))
                .thenReturn(FetchAttemptHeartbeatDao.HeartbeatWriteResult.updated(TASK_UUID, ATTEMPT_UUID, ATTEMPT_NO));
        FetchTopicConsumer consumer = newConsumer(attemptDao);
        Object run = newRunningTask(mockContext());
        Map<String, Object> states = runningRunStates(consumer);
        states.put(RUN_KEY, run);

        Logger logger = (Logger) LoggerFactory.getLogger(FetchTopicConsumer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            invokeMaintenanceTick(consumer);
        } finally {
            logger.detachAppender(appender);
            states.remove(RUN_KEY);
        }

        verify(attemptDao).writeHeartbeatOrReject(eq(TASK_UUID), eq(ATTEMPT_UUID), eq(ATTEMPT_NO), any(OffsetDateTime.class));
        assertTrue(((Long) getField(run, "lastHeartbeatAt")) > 0L, "正常写回后应更新本地 lastHeartbeatAt");
        assertFalse(appender.list.stream()
                        .anyMatch(event -> event.getFormattedMessage().contains("心跳写回被拒绝")),
                "正常写回不应记录拒绝日志");
    }
}
