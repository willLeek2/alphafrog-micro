package world.willfrog.alphafrogmicro.domestic.fetch.utils;

import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchLimitGuard;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchRedaction;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchTaskContext;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchUpstreamError;
import world.willfrog.alphafrogmicro.domestic.fetch.LimitExceededException;
import world.willfrog.alphafrogmicro.domestic.fetch.TaskCancelledException;
import world.willfrog.alphafrogmicro.domestic.fetch.TushareRequestTraceService;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * TuShare HTTP 请求工具。
 * <p>保持原有返回约定：成功返回解析后的 JSONObject，失败返回 null。新增能力：
 * <ul>
 *   <li>连接超时与读取超时都取 min(admin-fetch 的 request_timeout_seconds, 当前任务剩余运行时长)，
 *       并遵循任务取消/超时标志；响应返回后、交给调用方写库前会再核对一次取消标志；</li>
 *   <li>响应体按任务的 max_response_bytes 上限流式读取，超限抛 {@link LimitExceededException}；</li>
 *   <li>请求并发用任务信号量限制（可中断等待）；</li>
 *   <li>每次失败都把 HTTP 状态码 / 上游 code / msg / 网络异常类型记录到 {@link FetchTaskContext}，
 *       供消费端生成 error_detail；无上下文（定时任务）时只记日志，行为不变。</li>
 * </ul></p>
 */
@Component
@Slf4j
public class TuShareRequestUtils {

    public static final String DATA_SOURCE = "tushare";

    private static final int READ_BUFFER_BYTES = 8192;
    /** 写进上游错误原文前先限制长度，避免把超大响应体整段留在上下文里（先脱敏再截断）。 */
    private static final int STORED_UPSTREAM_BODY_MAX_CHARS = 8000;

    @Value("${tushare.token}")
    private String tushareToken;

    @Value("${tushare.api-url:http://api.tushare.pro}")
    private String apiUrl = "http://api.tushare.pro";

    private final TushareRequestTraceService traceService;
    private final AdminFetchConfig adminFetchConfig;

    @Autowired
    public TuShareRequestUtils(TushareRequestTraceService traceService, AdminFetchConfig adminFetchConfig) {
        this.traceService = traceService;
        this.adminFetchConfig = adminFetchConfig;
    }

    /** 测试用：不读 admin-fetch 配置，使用默认值。 */
    TuShareRequestUtils(TushareRequestTraceService traceService) {
        this(traceService, null);
    }

    private AdminFetchSettings currentSettings() {
        if (adminFetchConfig != null) {
            try {
                AdminFetchSettings current = adminFetchConfig.current();
                if (current != null) {
                    return current;
                }
            } catch (Exception e) {
                log.warn("读取 admin-fetch 配置失败，使用默认值: {}", e.getMessage());
            }
        }
        return AdminFetchSettings.defaults();
    }

    public JSONObject createTusharePostRequest(Map<String, Object> params) {
        FetchTaskContext ctx = FetchTaskContext.current();
        String apiName = extractApiName(params);
        AdminFetchSettings settings = currentSettings();
        String requestParamsSummary = FetchRedaction.summarizeParams(params,
                Math.max(1, settings.requestParamsSummaryMaxChars()));
        if (ctx != null) {
            ctx.clearUpstreamError();
            ctx.noteRequest(DATA_SOURCE, apiName, requestParamsSummary);
        }

        if (tushareToken == null || tushareToken.isBlank()) {
            log.error("TuShare token is not configured, aborting request");
            recordError(ctx, new FetchUpstreamError(
                    FetchUpstreamError.Kind.CONFIG_MISSING_TOKEN, DATA_SOURCE, apiName,
                    null, "TuShare token 未配置", null, null, requestParamsSummary, System.currentTimeMillis()));
            return null;
        }

        String jsonParamsString = null;
        try {
            // 无上下文时以下检查全部放行，行为与旧版一致（但 HTTP 超时仍生效）
            FetchLimitGuard.checkBeforeRequest();
            boolean permitHeld = FetchLimitGuard.acquirePermit();
            try {
                JSONObject jsonParams = new JSONObject();
                jsonParams.put("token", tushareToken);
                if (params != null) {
                    jsonParams.putAll(params);
                }
                jsonParamsString = jsonParams.toString();
                // 调试请求在交给收集服务前先脱敏，收集服务写入前还会再脱敏一次
                traceService.record(FetchRedaction.redact(jsonParamsString));

                int timeoutSeconds = FetchLimitGuard.readTimeoutSeconds(
                        Math.max(1, currentSettings().requestTimeoutSeconds()));
                RequestConfig requestConfig = RequestConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(timeoutSeconds))
                        .setConnectionRequestTimeout(Timeout.ofSeconds(timeoutSeconds))
                        .setResponseTimeout(Timeout.ofSeconds(timeoutSeconds))
                        .build();

                try (CloseableHttpClient httpClient = HttpClients.custom()
                        .setDefaultRequestConfig(requestConfig)
                        .build()) {
                    HttpPost request = new HttpPost(apiUrl);
                    request.setHeader("Content-Type", "application/json");
                    StringEntity entity = new StringEntity(jsonParamsString, ContentType.APPLICATION_JSON);
                    request.setEntity(entity);

                    long startMs = System.currentTimeMillis();
                    try (ClassicHttpResponse response = httpClient.execute(request)) {
                        HttpEntity responseEntity = response.getEntity();
                        if (responseEntity == null) {
                            log.warn("TuShare response entity is empty, status={}", response.getCode());
                            recordError(ctx, new FetchUpstreamError(
                                    FetchUpstreamError.Kind.UNEXPECTED_RESPONSE, DATA_SOURCE, apiName,
                                    null, "TuShare 响应体为空", response.getCode(), null,
                                    requestParamsSummary, System.currentTimeMillis()));
                            return null;
                        }
                        String responseBody = readBodyBounded(responseEntity);
                        long costMs = System.currentTimeMillis() - startMs;
                        int statusCode = response.getCode();
                        if (statusCode != 200) {
                            log.warn("TuShare HTTP status not OK: status={} cost_ms={}", statusCode, costMs);
                            recordError(ctx, new FetchUpstreamError(
                                    FetchUpstreamError.Kind.HTTP_STATUS, DATA_SOURCE, apiName,
                                    null, storeErrorBody(responseBody), statusCode, null,
                                    requestParamsSummary, System.currentTimeMillis()));
                            return null;
                        }
                        JSONObject responseJson;
                        try {
                            responseJson = JSONObject.parseObject(responseBody);
                        } catch (Exception parseEx) {
                            responseJson = null;
                        }
                        if (responseJson == null) {
                            log.warn("TuShare response is not JSON, cost_ms={}", costMs);
                            recordError(ctx, new FetchUpstreamError(
                                    FetchUpstreamError.Kind.UNEXPECTED_RESPONSE, DATA_SOURCE, apiName,
                                    null, "TuShare 响应不是合法 JSON: " + storeErrorBody(responseBody),
                                    statusCode, null, requestParamsSummary, System.currentTimeMillis()));
                            return null;
                        }

                        Integer code = responseJson.getInteger("code");
                        String msg = responseJson.getString("msg");
                        // TuShare 以 code!=0 表示接口层错误（权限不足、参数非法、限流等）；
                        // 此时 items 为空，必须按失败返回 null，否则调用方会把错误当成「成功、0 行」。
                        if (code != null && code != 0) {
                            JSONObject dataObject = responseJson.getJSONObject("data");
                            com.alibaba.fastjson.JSONArray fetchedFields = dataObject == null ? null : dataObject.getJSONArray("fields");
                            com.alibaba.fastjson.JSONArray fetchedData = dataObject == null ? null : dataObject.getJSONArray("items");
                            int fieldsSize = fetchedFields == null ? 0 : fetchedFields.size();
                            int dataSize = fetchedData == null ? 0 : fetchedData.size();
                            log.warn("TuShare response code not zero: api={} code={} msg={} fields_size={} items_size={} cost_ms={}",
                                    apiName, code, FetchRedaction.redact(msg), fieldsSize, dataSize, costMs);
                            recordError(ctx, new FetchUpstreamError(
                                    FetchUpstreamError.Kind.BUSINESS_ERROR, DATA_SOURCE, apiName,
                                    String.valueOf(code), FetchRedaction.redact(msg), statusCode, null,
                                    requestParamsSummary, System.currentTimeMillis()));
                            return null;
                        }
                        if (responseJson.getJSONObject("data") == null) {
                            // 上游返回 code=0 却没有 data 对象，属于格式异常；按“上游响应异常”记录，
                            // 返回 null 让调用方按失败处理，避免调用方取 data 字段时抛空指针。
                            FetchLimitGuard.recheckCancelNow();
                            log.warn("TuShare response missing data field: api={} cost_ms={}", apiName, costMs);
                            recordError(ctx, new FetchUpstreamError(
                                    FetchUpstreamError.Kind.UNEXPECTED_RESPONSE, DATA_SOURCE, apiName,
                                    null, "TuShare 响应缺少 data 字段", statusCode, null,
                                    requestParamsSummary, System.currentTimeMillis()));
                            return null;
                        }
                        // 响应返回后、交给调用方写库/汇报前再核对一次取消标志：已取消则丢弃晚到结果
                        FetchLimitGuard.recheckCancelNow();
                        return responseJson;
                    }
                }
            } finally {
                FetchLimitGuard.releasePermit(permitHeld);
            }
        } catch (LimitExceededException | TaskCancelledException e) {
            throw e;
        } catch (Exception e) {
            // 取消/超时打断网络读取时，优先按取消/超时归类，而不是记成网络错误
            if (ctx != null && (ctx.isRuntimeExceeded() || ctx.isCancelRequested() || Thread.currentThread().isInterrupted())) {
                FetchLimitGuard.translateInterrupt();
            }
            String safeMessage = FetchRedaction.redact(e.getMessage());
            log.error("Error occurred while fetching data from TuShare, api={}, error={}: {}",
                    apiName, e.getClass().getSimpleName(), safeMessage);
            recordError(ctx, new FetchUpstreamError(
                    FetchUpstreamError.Kind.NETWORK, DATA_SOURCE, apiName,
                    null, safeMessage, null, e.getClass().getSimpleName(),
                    requestParamsSummary, System.currentTimeMillis()));
            return null;
        }
    }

    /**
     * 按任务响应体上限读取响应体。有上限时边读边计数，超过上限立即抛
     * {@link LimitExceededException}（actualValue 优先用 Content-Length，其次用已读字节数）；
     * 没有上下文时不限制（保持旧行为）。
     */
    private String readBodyBounded(HttpEntity entity) throws Exception {
        long maxBytes = FetchLimitGuard.responseByteLimit();
        if (maxBytes > 0) {
            long contentLength = entity.getContentLength();
            if (contentLength > maxBytes) {
                throw new LimitExceededException(LimitExceededException.MAX_RESPONSE_BYTES, contentLength, maxBytes);
            }
        }
        try (InputStream in = entity.getContent()) {
            if (in == null) {
                return "";
            }
            if (maxBytes <= 0) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[READ_BUFFER_BYTES];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new LimitExceededException(LimitExceededException.MAX_RESPONSE_BYTES, total, maxBytes);
                }
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private void recordError(FetchTaskContext ctx, FetchUpstreamError error) {
        if (ctx != null) {
            ctx.recordUpstreamError(error);
        }
    }

    private String extractApiName(Map<String, Object> params) {
        if (params == null) {
            return null;
        }
        Object v = params.get("api_name");
        return v == null ? null : v.toString();
    }

    private String storeErrorBody(String body) {
        if (body == null) {
            return null;
        }
        return FetchRedaction.redactAndTruncate(body, STORED_UPSTREAM_BODY_MAX_CHARS);
    }

    /** 测试专用：设置 token 与请求地址（指向本地 mockwebserver）。 */
    void setTushareTokenForTest(String token) {
        this.tushareToken = token;
    }

    /** 测试专用：设置请求地址。 */
    void setApiUrlForTest(String apiUrl) {
        this.apiUrl = apiUrl;
    }
}
