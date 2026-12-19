package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchErrorCategory;

import static org.junit.jupiter.api.Assertions.*;

class FetchErrorClassifierTest {

    private FetchUpstreamError err(FetchUpstreamError.Kind kind, String code, String msg, Integer status) {
        return new FetchUpstreamError(kind, "tushare", "daily", code, msg, status, null, "params", 1000L);
    }

    @Test
    void networkAndTimeoutAnd5xxAnd429MapToTransient() {
        assertEquals(FetchErrorCategory.TRANSIENT_ERROR,
                FetchErrorClassifier.classify(err(FetchUpstreamError.Kind.NETWORK, null, "timeout", null)).category());
        assertEquals(FetchErrorCategory.TRANSIENT_ERROR,
                FetchErrorClassifier.classify(err(FetchUpstreamError.Kind.HTTP_STATUS, null, "err", 500)).category());
        assertEquals(FetchErrorCategory.TRANSIENT_ERROR,
                FetchErrorClassifier.classify(err(FetchUpstreamError.Kind.HTTP_STATUS, null, "err", 429)).category());
        assertEquals(FetchErrorCategory.TRANSIENT_ERROR,
                FetchErrorClassifier.classify(err(FetchUpstreamError.Kind.HTTP_STATUS, null, "err", 408)).category());
        assertFalse(FetchErrorClassifier.classify(err(FetchUpstreamError.Kind.HTTP_STATUS, null, "err", 503)).suspectDefinition());
    }

    @Test
    void upstreamBusinessErrorsMapToUnexpectedWithSuspectDefinition() {
        FetchErrorClassifier.Classification parameter = FetchErrorClassifier.classify(
                err(FetchUpstreamError.Kind.BUSINESS_ERROR, "40001", "参数错误：ts_code 不能为空", 200));
        assertEquals(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE, parameter.category());
        assertTrue(parameter.suspectDefinition());

        FetchErrorClassifier.Classification permission = FetchErrorClassifier.classify(
                err(FetchUpstreamError.Kind.BUSINESS_ERROR, "40003", "抱歉，您没有访问该接口的权限", 200));
        assertEquals(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE, permission.category());
        assertTrue(permission.suspectDefinition());
    }

    @Test
    void upstreamRateLimitAndTokenProblemsAreSeparated() {
        FetchErrorClassifier.Classification rate = FetchErrorClassifier.classify(
                err(FetchUpstreamError.Kind.BUSINESS_ERROR, "40203", "抱歉，您每分钟最多访问该接口200次", 200));
        assertEquals(FetchErrorCategory.TRANSIENT_ERROR, rate.category());
        assertFalse(rate.suspectDefinition());

        FetchErrorClassifier.Classification token = FetchErrorClassifier.classify(
                err(FetchUpstreamError.Kind.BUSINESS_ERROR, "40101", "token无效", 200));
        assertEquals(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR, token.category());
        assertFalse(token.suspectDefinition());

        FetchErrorClassifier.Classification missing = FetchErrorClassifier.classify(
                err(FetchUpstreamError.Kind.CONFIG_MISSING_TOKEN, null, "TuShare token 未配置", null));
        assertEquals(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR, missing.category());
        assertFalse(missing.suspectDefinition());
    }

    @Test
    void http4xxMapsToDeterministicConfigErrorWithSuspect() {
        FetchErrorClassifier.Classification e = FetchErrorClassifier.classify(
                err(FetchUpstreamError.Kind.HTTP_STATUS, null, "forbidden", 403));
        assertEquals(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR, e.category());
        assertTrue(e.suspectDefinition());
    }

    @Test
    void unexpectedResponseMapsToUnexpectedWithSuspect() {
        FetchErrorClassifier.Classification e = FetchErrorClassifier.classify(
                err(FetchUpstreamError.Kind.UNEXPECTED_RESPONSE, null, "not json", 200));
        assertEquals(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE, e.category());
        assertTrue(e.suspectDefinition());
    }

    @Test
    void buildErrorDetailRedactsThenTruncatesWithConfiguredLimits() {
        AdminFetchSettings settings = FetchTestSupport.settingsWithTimeoutsAndChars(1800, 30, 20, 40);
        JSONObject detail = FetchErrorClassifier.buildErrorDetail(
                FetchErrorCategory.TRANSIENT_ERROR,
                "summary token=secret123456789",
                "tushare", "daily",
                "{\"token\":\"secret123456789\",\"x\":\"y\"}",
                "500", "upstream body token=secret123456789",
                1234L, 2, false, settings);

        assertEquals("TRANSIENT_ERROR", detail.getString("errorCategory"));
        String summary = detail.getString("errorSummary");
        assertTrue(summary.length() <= 20);
        assertFalse(summary.contains("secret123456789"));
        assertTrue(summary.contains("***"));
        String params = detail.getString("requestParamsSummary");
        assertTrue(params.length() <= 40);
        assertFalse(params.contains("secret123456789"));
        assertTrue(params.contains("***"));
        String upstream = detail.getString("upstreamErrorMessage");
        assertTrue(upstream.length() <= 30);
        assertFalse(upstream.contains("secret123456789"));
        assertTrue(upstream.contains("***"));
        assertEquals(2, detail.getInteger("attemptNo"));
        assertEquals(1234L, detail.getLongValue("occurredAt"));
        assertFalse(detail.getBooleanValue("suspectDefinition"));
    }

    @Test
    void taskLimitsPreferMessageValuesAndFallbackToConfigDefaults() {
        AdminFetchSettings settings = FetchTestSupport.settings(100, 10, 1000, 3, 5000, 4000);
        JSONObject limits = new JSONObject();
        limits.put("max_runtime_seconds", 50);
        limits.put("max_pages", 0);
        limits.put("max_items", "abc");
        limits.put("max_concurrent_requests", 1);
        limits.put("max_response_bytes", 2048);
        limits.put("log_max_chars", 3000);

        FetchTaskLimits parsed = FetchTaskLimits.from(limits, settings);
        assertEquals(50, parsed.maxRuntimeSeconds());
        assertEquals(10, parsed.maxPages());
        assertEquals(1000, parsed.maxItems());
        assertEquals(1, parsed.maxConcurrentRequests());
        assertEquals(2048, parsed.maxResponseBytes());
        assertEquals(3000, parsed.logMaxChars());

        FetchTaskLimits defaults = FetchTaskLimits.from(null, settings);
        assertEquals(100, defaults.maxRuntimeSeconds());
        assertEquals(10, defaults.maxPages());
        assertEquals(1000, defaults.maxItems());
        assertEquals(3, defaults.maxConcurrentRequests());
        assertEquals(5000, defaults.maxResponseBytes());
        assertEquals(4000, defaults.logMaxChars());
    }
}
