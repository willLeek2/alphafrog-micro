package world.willfrog.alphafrogmicro.domestic.fetch;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson.JSONObject;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagAnnouncementFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagResearchReportFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.tiingo.TiingoUsMarketFetchJob;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyFetchAllByDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyFetchByTradeDateRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyFetchByTradeDateResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticindexDailyFetchAllByDateRangeRequest;

import java.lang.reflect.Field;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 执行侧 {@link FetchTopicConsumer} 的竞态与拒绝日志测试：
 * <ul>
 *   <li>阻塞项 5：任务已写入数据后才写入取消标志时，晚到结果不能把条数清成 0，
 *       应保留实际条数并在条数大于 0 时记 PARTIAL；</li>
 *   <li>阻塞项 3：迟到开始被拒绝时日志必须带 taskUuid、attemptUuid、attemptNo 和被拒原因。</li>
 * </ul>
 */
class FetchTopicConsumerTest {

    private static final String TASK_UUID = "task-1";
    private static final String ATTEMPT_UUID = "attempt-1";
    private static final String JOB_UUID = "job-1";
    private static final int ATTEMPT_NO = 2;

    private final List<FetchTopicConsumer> consumers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (FetchTopicConsumer consumer : consumers) {
            try {
                consumer.shutdown();
            } catch (Exception ignored) {
            }
        }
    }

    /** 测试夹具：构造可运行的消费端，RabbitMQ 只把发出的消息收集到内存列表。 */
    private final class Fixture {
        final DomesticIndexFetchServiceImpl indexService = mock(DomesticIndexFetchServiceImpl.class);
        final DomesticFundFetchServiceImpl fundService = mock(DomesticFundFetchServiceImpl.class);
        final DomesticStockFetchServiceImpl stockService = mock(DomesticStockFetchServiceImpl.class);
        final DomesticTradeCalendarFetchService calendarService = mock(DomesticTradeCalendarFetchService.class);
        final RagAnnouncementFetchJob annJob = mock(RagAnnouncementFetchJob.class);
        final RagResearchReportFetchJob reportJob = mock(RagResearchReportFetchJob.class);
        final TiingoUsMarketFetchJob tiingoJob = mock(TiingoUsMarketFetchJob.class);
        final RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
        final FetchTaskParamResolver paramResolver = mock(FetchTaskParamResolver.class);
        final TushareRequestTraceService traceService = mock(TushareRequestTraceService.class);
        final FetchTaskLeaseManager leaseManager = mock(FetchTaskLeaseManager.class);
        final FetchAttemptHeartbeatDao attemptDao = mock(FetchAttemptHeartbeatDao.class);
        final AdminFetchConfig config = FetchTestSupport.configReturning(AdminFetchSettings.DEFAULT);
        final ExecutorService executor = Executors.newSingleThreadExecutor();

        final List<String> sentMessages = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch resultLatch = new CountDownLatch(1);
        final FetchTopicConsumer consumer;

        Fixture() {
            doAnswer(invocation -> {
                Object rawMessage = invocation.getArgument(2);
                String message = String.valueOf(rawMessage);
                sentMessages.add(message);
                if (message.contains("\"event\":\"result\"")) {
                    resultLatch.countDown();
                }
                return null;
            }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class));

            Map<String, Object> params = new LinkedHashMap<>();
            params.put("start_date", "20261201");
            params.put("end_date", "20261201");
            params.put("offset", 0);
            params.put("limit", 10);
            when(paramResolver.resolveForExecution(anyString(), anyInt(), anyMap(), any())).thenReturn(params);
            when(leaseManager.writeLease(anyString(), anyString(), any(), anyInt()))
                    .thenReturn(System.currentTimeMillis() + 60_000L);
            when(attemptDao.markStarted(anyString(), any(OffsetDateTime.class))).thenReturn(1);

            consumer = new FetchTopicConsumer(indexService, fundService, stockService, calendarService,
                    annJob, reportJob, tiingoJob, rabbitTemplate, paramResolver, traceService,
                    leaseManager, attemptDao, config);
            try {
                Field field = FetchTopicConsumer.class.getDeclaredField("taskExecutor");
                field.setAccessible(true);
                field.set(consumer, executor);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            consumers.add(consumer);
        }

        void dispatch(String message) throws Exception {
            Channel channel = mock(Channel.class);
            consumer.listenFetchTask(message, channel, 7L);
            verify(channel).basicAck(7L, false);
        }

        void dispatchAnnFetch(String message) throws Exception {
            dispatch(message);
        }

        void awaitResultAndExecutorDone() throws Exception {
            assertTrue(resultLatch.await(5, TimeUnit.SECONDS), "5 秒内没有发出 result 消息");
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "任务线程未在 5 秒内结束");
        }

        void awaitExecutorDoneWithoutResult() throws Exception {
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "任务线程未在 5 秒内结束");
        }

        JSONObject resultPayload() {
            synchronized (sentMessages) {
                for (String message : sentMessages) {
                    JSONObject obj = JSONObject.parseObject(message);
                    if (obj != null && "result".equals(obj.getString("event"))) {
                        return obj;
                    }
                }
            }
            return null;
        }
    }

    private static String annFetchMessage() {
        JSONObject message = new JSONObject();
        message.put("task_uuid", TASK_UUID);
        message.put("attempt_uuid", ATTEMPT_UUID);
        message.put("attempt_no", ATTEMPT_NO);
        message.put("job_uuid", JOB_UUID);
        message.put("task_name", "rag_ann_fetch");
        message.put("task_sub_type", 1);
        JSONObject params = new JSONObject();
        params.put("start_date", "20261201");
        params.put("end_date", "20261201");
        params.put("offset", 0);
        params.put("limit", 10);
        message.put("task_params", params);
        return message.toJSONString();
    }

    private static String indexQuoteMessage(int taskSubType, Map<String, Object> params) {
        JSONObject message = new JSONObject();
        message.put("task_uuid", TASK_UUID);
        message.put("attempt_uuid", ATTEMPT_UUID);
        message.put("attempt_no", ATTEMPT_NO);
        message.put("job_uuid", JOB_UUID);
        message.put("task_name", "index_quote");
        message.put("task_sub_type", taskSubType);
        message.put("task_params", params);
        message.put("resolved_params", params);
        return message.toJSONString();
    }

    @Test
    void explicitIndexCodesShouldBeCanonicalizedAndMappedIntoTradeDateRequest() throws Exception {
        Fixture f = new Fixture();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("trade_date", "20261218");
        params.put("index_batch_limit", 10);
        params.put("ts_codes", "000009.sh, 000010.SH,000009.SH");
        when(f.paramResolver.resolveForExecution(anyString(), anyInt(), anyMap(), any())).thenReturn(params);
        when(f.indexService.fetchDomesticIndexDailyByTradeDate(any())).thenReturn(
                DomesticIndexDailyFetchByTradeDateResponse.newBuilder().setStatus("success").setFetchedItemsCount(0).build());

        f.dispatch(indexQuoteMessage(1, params));
        f.awaitResultAndExecutorDone();

        ArgumentCaptor<DomesticIndexDailyFetchByTradeDateRequest> captor =
                ArgumentCaptor.forClass(DomesticIndexDailyFetchByTradeDateRequest.class);
        verify(f.indexService).fetchDomesticIndexDailyByTradeDate(captor.capture());
        assertEquals(List.of("000009.SH", "000010.SH"), captor.getValue().getTsCodesList());
        assertEquals("success", f.resultPayload().getString("status"));
    }

    @Test
    void explicitIndexCodesShouldBeMappedIntoDateRangeRequest() throws Exception {
        Fixture f = new Fixture();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("start_date", "20261201");
        params.put("end_date", "20261218");
        params.put("index_batch_limit", 10);
        params.put("ts_codes", "000009.sh,000010.SH");
        when(f.paramResolver.resolveForExecution(anyString(), anyInt(), anyMap(), any())).thenReturn(params);
        when(f.indexService.fetchDomesticIndexDailyAllByDateRange(any())).thenReturn(
                DomesticIndexDailyFetchAllByDateRangeResponse.newBuilder().setStatus("success").setFetchedItemsCount(0).build());

        f.dispatch(indexQuoteMessage(3, params));
        f.awaitResultAndExecutorDone();

        ArgumentCaptor<DomesticindexDailyFetchAllByDateRangeRequest> captor =
                ArgumentCaptor.forClass(DomesticindexDailyFetchAllByDateRangeRequest.class);
        verify(f.indexService).fetchDomesticIndexDailyAllByDateRange(captor.capture());
        assertEquals(List.of("000009.SH", "000010.SH"), captor.getValue().getTsCodesList());
        assertEquals("success", f.resultPayload().getString("status"));
    }

    @Test
    void unknownIndexCodesShouldReportAllCodesAsInvalidParam() throws Exception {
        Fixture f = new Fixture();
        List<String> unknownCodes = IntStream.range(0, 1000)
                .mapToObj(i -> String.format("BAD%04d.SH", i))
                .toList();
        String allUnknownCodes = String.join(",", unknownCodes);
        String fullMessage = "指定指数代码不在本地指数名录: " + allUnknownCodes;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("trade_date", "20261218");
        params.put("index_batch_limit", 1000);
        params.put("ts_codes", allUnknownCodes);
        when(f.paramResolver.resolveForExecution(anyString(), anyInt(), anyMap(), any())).thenReturn(params);
        when(f.indexService.fetchDomesticIndexDailyByTradeDate(any())).thenReturn(
                DomesticIndexDailyFetchByTradeDateResponse.newBuilder().setStatus("failure")
                        .setFetchedItemsCount(DomesticIndexFetchServiceImpl.INVALID_TS_CODES_RESULT)
                        .setMessage(fullMessage).build());

        f.dispatch(indexQuoteMessage(1, params));
        f.awaitResultAndExecutorDone();

        JSONObject result = f.resultPayload();
        assertEquals("failure", result.getString("status"));
        assertEquals(fullMessage, result.getString("message"),
                "1000 个名录外代码超过 8000 字符时也必须完整写入任务消息");
        JSONObject errorDetail = result.getJSONObject("error_detail");
        assertEquals("INVALID_PARAM", errorDetail.getString("errorCategory"));
        assertEquals("ts_codes", errorDetail.getString("parameter"));
        assertEquals(fullMessage.substring(0, 500), errorDetail.getString("errorSummary"),
                "错误摘要仍沿用 500 字符上限，完整代码由任务消息保存");
        verify(f.indexService, times(1)).fetchDomesticIndexDailyByTradeDate(any());
    }

    @Test
    void blankCodeElementShouldBeRejectedBeforeCallingIndexService() throws Exception {
        Fixture f = new Fixture();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("trade_date", "20261218");
        params.put("index_batch_limit", 10);
        params.put("ts_codes", "000009.SH,,000010.SH");
        when(f.paramResolver.resolveForExecution(anyString(), anyInt(), anyMap(), any())).thenReturn(params);

        f.dispatch(indexQuoteMessage(1, params));
        f.awaitResultAndExecutorDone();

        JSONObject result = f.resultPayload();
        assertEquals("failure", result.getString("status"));
        assertEquals("INVALID_PARAM", result.getJSONObject("error_detail").getString("errorCategory"));
        assertTrue(result.getString("message").contains("空白指数代码"), result.toJSONString());
        verify(f.indexService, never()).fetchDomesticIndexDailyByTradeDate(any());
    }

    @Test
    void lateCancelAfterItemsWrittenKeepsFetchedCountAndMarksPartial() throws Exception {
        Fixture f = new Fixture();
        AtomicBoolean fetchFinished = new AtomicBoolean(false);
        when(f.annJob.fetchRange(anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenAnswer(invocation -> {
                    fetchFinished.set(true);
                    return 7;
                });
        // 开始前与运行中读不到取消标志；任务刚跑完、结果上报前才写入 GRACEFUL 标志
        when(f.leaseManager.readCancelFlag(TASK_UUID))
                .thenAnswer(invocation -> fetchFinished.get() ? "GRACEFUL" : null);

        f.dispatchAnnFetch(annFetchMessage());
        f.awaitResultAndExecutorDone();

        JSONObject result = f.resultPayload();
        assertTrue(result != null, "应发出 result 消息，实际消息=" + f.sentMessages);
        assertEquals("cancelled", result.getString("status"));
        assertEquals(7, result.getIntValue("fetched_items_count"),
                "取消时已经写入的 7 条不能丢成 0");
        assertEquals("PARTIAL", result.getString("completion_status"),
                "已写入条数大于 0 时应标记为部分完成 PARTIAL");
        assertTrue(result.getString("message").contains("GRACEFUL"), result.toJSONString());
    }

    @Test
    void lateCancelWithZeroItemsReportsNone() throws Exception {
        Fixture f = new Fixture();
        AtomicBoolean fetchFinished = new AtomicBoolean(false);
        when(f.annJob.fetchRange(anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenAnswer(invocation -> {
                    fetchFinished.set(true);
                    return 0;
                });
        when(f.leaseManager.readCancelFlag(TASK_UUID))
                .thenAnswer(invocation -> fetchFinished.get() ? "GRACEFUL" : null);

        f.dispatchAnnFetch(annFetchMessage());
        f.awaitResultAndExecutorDone();

        JSONObject result = f.resultPayload();
        assertTrue(result != null, "应发出 result 消息，实际消息=" + f.sentMessages);
        assertEquals("cancelled", result.getString("status"));
        assertEquals(0, result.getIntValue("fetched_items_count"));
        assertEquals("NONE", result.getString("completion_status"));
    }

    @Test
    void normalCancelledOutcomeStillKeepsOriginalPartialCount() throws Exception {
        Fixture f = new Fixture();
        when(f.annJob.fetchRange(anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenAnswer(invocation -> {
                    FetchTaskContext.current().addItems(4);
                    throw new TaskCancelledException("cancelled by admin", false);
                });

        f.dispatchAnnFetch(annFetchMessage());
        f.awaitResultAndExecutorDone();

        JSONObject result = f.resultPayload();
        assertTrue(result != null, "应发出 result 消息，实际消息=" + f.sentMessages);
        assertEquals("cancelled", result.getString("status"));
        assertEquals(4, result.getIntValue("fetched_items_count"));
        assertEquals("PARTIAL", result.getString("completion_status"));
        assertTrue(result.getString("message").contains("cancelled by admin"), result.toJSONString());
    }

    @Test
    void lateStartRejectionLogContainsTaskAttemptNoAndReason() throws Exception {
        Fixture f = new Fixture();
        when(f.attemptDao.markStarted(anyString(), any(OffsetDateTime.class))).thenReturn(0);
        Logger logger = (Logger) LoggerFactory.getLogger(FetchTopicConsumer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            f.dispatchAnnFetch(annFetchMessage());
            f.awaitExecutorDoneWithoutResult();
            assertTrue(f.sentMessages.isEmpty(), "尝试已不是 PENDING 时不应发出 started/result 消息");
            verify(f.annJob, never()).fetchRange(anyString(), anyString(), anyString(), anyInt(), anyInt());
            verify(f.leaseManager).deleteLeaseIfOwned(TASK_UUID, ATTEMPT_UUID);

            String rejectionLog = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(msg -> msg.contains("迟到/重复开始被拒绝"))
                    .findFirst().orElse(null);
            assertTrue(rejectionLog != null, "应记录迟到开始被拒绝的日志，实际日志=" + appender.list);
            assertTrue(rejectionLog.contains("taskUuid=" + TASK_UUID), rejectionLog);
            assertTrue(rejectionLog.contains("attemptUuid=" + ATTEMPT_UUID), rejectionLog);
            assertTrue(rejectionLog.contains("attemptNo=" + ATTEMPT_NO), rejectionLog);
            assertTrue(rejectionLog.contains("reason=attempt_not_pending"), rejectionLog);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
