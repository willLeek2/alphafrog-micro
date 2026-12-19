package world.willfrog.alphafrogmicro.domestic.fetch.utils;

import com.alibaba.fastjson.JSONObject;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchTaskContext;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchTaskLimits;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchTestSupport;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchUpstreamError;
import world.willfrog.alphafrogmicro.domestic.fetch.LimitExceededException;
import world.willfrog.alphafrogmicro.domestic.fetch.TaskCancelledException;
import world.willfrog.alphafrogmicro.domestic.fetch.TushareRequestTraceService;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class TuShareRequestUtilsTest {

    private MockWebServer server;
    private TushareRequestTraceService traceService;
    private TuShareRequestUtils utils;

    @AfterEach
    void tearDown() throws Exception {
        FetchTaskContext.clear();
        Thread.interrupted();
        if (server != null) {
            server.shutdown();
        }
    }

    private void startServer() throws Exception {
        server = new MockWebServer();
        server.start();
        traceService = mock(TushareRequestTraceService.class);
        AdminFetchSettings settings = FetchTestSupport.settings(60, 10, 1000, 2, 100, 8000);
        AdminFetchConfig config = FetchTestSupport.configReturning(settings);
        utils = new TuShareRequestUtils(traceService, config);
        utils.setTushareTokenForTest("test-token-secret");
        utils.setApiUrlForTest(server.url("/").toString());
    }

    private FetchTaskContext bind(FetchTaskLimits limits) {
        FetchTaskContext ctx = new FetchTaskContext("task-1", "index_quote", "attempt-1", 1, "job-1",
                limits, null);
        FetchTaskContext.set(ctx);
        return ctx;
    }

    private Map<String, Object> params() {
        Map<String, Object> params = new HashMap<>();
        params.put("api_name", "index_daily");
        Map<String, Object> q = new HashMap<>();
        q.put("ts_code", "000001.SH");
        params.put("params", q);
        params.put("fields", "ts_code,trade_date,close");
        return params;
    }

    @Test
    void responseBodyOverLimitThrowsLimitExceeded() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("x".repeat(500)));
        bind(FetchTestSupport.limits(60, 10, 1000, 2, 100, 8000));

        LimitExceededException e = assertThrows(LimitExceededException.class,
                () -> utils.createTusharePostRequest(params()));
        assertEquals(LimitExceededException.MAX_RESPONSE_BYTES, e.getLimitName());
        assertEquals(100, e.getLimitValue());
        assertTrue(e.getActualValue() > 100);
    }

    @Test
    void successfulRequestCountsPageAndTraceIsRedacted() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"code\":0,\"msg\":\"\",\"data\":{\"fields\":[\"a\"],\"items\":[[1]]}}"));
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000));

        JSONObject result = utils.createTusharePostRequest(params());
        assertNotNull(result);
        assertEquals(0, result.getIntValue("code"));
        assertEquals(1, ctx.getPages());
        assertFalse(ctx.hasUpstreamError());
        assertEquals("tushare", ctx.getLastDataSource());
        assertEquals("index_daily", ctx.getLastApiName());

        // 发给上游的请求体里仍有真实 token
        RecordedRequest sent = server.takeRequest();
        assertTrue(sent.getBody().readUtf8().contains("test-token-secret"));
        // 调试请求记录里 token 已脱敏
        verify(traceService).record(contains("***"));
        verify(traceService, never()).record(contains("test-token-secret"));
    }

    @Test
    void responseOverLimitStillRecordsTraceButNotUpstreamError() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("x".repeat(500)));
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 100, 8000));
        assertThrows(LimitExceededException.class, () -> utils.createTusharePostRequest(params()));
        verify(traceService).record(contains("***"));
        assertFalse(ctx.hasUpstreamError());
    }

    @Test
    void upstreamBusinessErrorRecordsErrorAndRedactsMessage() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"code\":40001,\"msg\":\"bad token=topsecret123\",\"data\":null}"));
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000));

        assertNull(utils.createTusharePostRequest(params()));
        FetchUpstreamError err = ctx.getLastUpstreamError();
        assertNotNull(err);
        assertEquals(FetchUpstreamError.Kind.BUSINESS_ERROR, err.getKind());
        assertEquals("40001", err.getUpstreamErrorCode());
        assertFalse(err.getUpstreamErrorMessage().contains("topsecret123"));
        assertTrue(err.getUpstreamErrorMessage().contains("***"));
    }

    @Test
    void http500RecordsHttpStatusAndRedactsBody() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(500)
                .setBody("{\"token\":\"leak-secret\",\"error\":\"boom\"}"));
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000));

        assertNull(utils.createTusharePostRequest(params()));
        FetchUpstreamError err = ctx.getLastUpstreamError();
        assertNotNull(err);
        assertEquals(FetchUpstreamError.Kind.HTTP_STATUS, err.getKind());
        assertEquals(500, err.getHttpStatus());
        assertFalse(err.getUpstreamErrorMessage().contains("leak-secret"));
        assertTrue(err.getUpstreamErrorMessage().contains("***"));
    }

    @Test
    void networkFailureRecordsNetworkError() throws Exception {
        startServer();
        server.shutdown();
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000));

        assertNull(utils.createTusharePostRequest(params()));
        FetchUpstreamError err = ctx.getLastUpstreamError();
        assertNotNull(err);
        assertEquals(FetchUpstreamError.Kind.NETWORK, err.getKind());
    }

    @Test
    void missingTokenRecordsConfigErrorWithoutHttp() throws Exception {
        startServer();
        utils.setTushareTokenForTest("");
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000));

        assertNull(utils.createTusharePostRequest(params()));
        FetchUpstreamError err = ctx.getLastUpstreamError();
        assertNotNull(err);
        assertEquals(FetchUpstreamError.Kind.CONFIG_MISSING_TOKEN, err.getKind());
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void missingDataObjectRecordsUnexpectedResponse() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"code\":0,\"msg\":\"\",\"data\":null}"));
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000));

        assertNull(utils.createTusharePostRequest(params()));
        FetchUpstreamError err = ctx.getLastUpstreamError();
        assertNotNull(err);
        assertEquals(FetchUpstreamError.Kind.UNEXPECTED_RESPONSE, err.getKind());
    }

    @Test
    void cancelFlagSetWhileWaitingIsCheckedAfterResponse() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"code\":0,\"msg\":\"\",\"data\":{\"fields\":[\"a\"],\"items\":[]}}"));
        AtomicInteger polls = new AtomicInteger();
        FetchTaskContext ctx = new FetchTaskContext("task-1", "index_quote", "attempt-1", 1, "job-1",
                FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000),
                () -> polls.getAndIncrement() == 0 ? null : "GRACEFUL");
        FetchTaskContext.set(ctx);

        TaskCancelledException e = assertThrows(TaskCancelledException.class,
                () -> utils.createTusharePostRequest(params()));
        assertFalse(e.isForced());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void requestParamsSummaryIsRedactedAndLimitedByConfig() throws Exception {
        startServer();
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"code\":0,\"msg\":\"\",\"data\":{\"fields\":[\"a\"],\"items\":[]}}"));
        AdminFetchSettings settings = FetchTestSupport.settingsWithTimeoutsAndChars(1800, 4000, 500, 30);
        utils = new TuShareRequestUtils(traceService, FetchTestSupport.configReturning(settings));
        utils.setTushareTokenForTest("test-token-secret");
        utils.setApiUrlForTest(server.url("/").toString());
        FetchTaskContext ctx = bind(FetchTestSupport.limits(60, 10, 1000, 2, 4096, 8000));
        Map<String, Object> params = params();
        @SuppressWarnings("unchecked")
        Map<String, Object> q = (Map<String, Object>) params.get("params");
        q.put("token", "secret-in-params");
        q.put("long_field", "a".repeat(200));

        assertNotNull(utils.createTusharePostRequest(params));
        String summary = ctx.getLastRequestParamsSummary();
        assertNotNull(summary);
        assertTrue(summary.length() <= 30);
        assertFalse(summary.contains("secret-in-params"));
    }
}
