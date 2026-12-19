package world.willfrog.agent.platform.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import world.willfrog.agent.platform.service.AgentRunTraceCredentialMasker.MaskResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运行轨迹长期留存凭据替换器单元测试。
 *
 * <p>覆盖：嵌套 JSON、请求/响应头、URL 查询参数、自由文本、常见密钥前缀、已知密钥值（无常见前缀、轮换、空值/过短值）、
 * JWT、用量字段不误遮、PII/交易数据保留、幂等、非法 JSON 降级、空内容、异常不外抛与日志不泄露。</p>
 */
class AgentRunTraceCredentialMaskerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String JWT = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"
            + ".eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ"
            + ".SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";

    private static final String REDACTED = AgentRunTraceCredentialMasker.REDACTED;

    @Test
    void nestedJsonMasksSensitiveKeysByNormalizedNameAndSuffix() throws Exception {
        String input = """
                {
                  "messages": [
                    {"role": "system", "content": "你是金融助手"},
                    {"role": "user", "content": [{"type": "text", "text": "普通问题"}]},
                    {"role": "assistant", "content": "上一轮回答"}
                  ],
                  "auth": {
                    "authorization": "bearer-value-001",
                    "proxy-authorization": "proxy-auth-value-002",
                    "x-api-key": "x-api-key-value-003",
                    "api-key": "api-key-value-004",
                    "x-auth-token": "x-auth-token-value-005",
                    "cookie": "session=cookie-value-006",
                    "set-cookie": "session=set-cookie-value-007",
                    "password": "password-value-008",
                    "passwd": "passwd-value-009",
                    "secret": "secret-value-010",
                    "client_secret": "client-secret-value-011",
                    "private_key": "private-key-value-012",
                    "credential": "credential-value-013",
                    "credentials": {"user": "u", "pass": "credentials-nested-value-014"},
                    "access_token": "access-token-value-015",
                    "refresh_token": "refresh-token-value-016",
                    "auth_token": "auth-token-value-017",
                    "bearer_token": "bearer-token-value-018",
                    "id_token": "id-token-value-019",
                    "session_token": "session-token-value-020",
                    "csrf_token": "csrf-token-value-021",
                    "openai_api_key": "openai-api-key-value-022",
                    "access_key": "access-key-value-023",
                    "access_key_id": "access-key-id-value-024",
                    "x-amz-security-token": "security-token-value-025",
                    "apiKey": "camel-api-key-value-026",
                    "sessionToken": "camel-session-token-value-027",
                    "my_custom_token": "custom-token-value-028"
                  },
                  "listValues": [
                    {"password": "list-password-value-029"},
                    ["sk-1234567890abcdef"]
                  ],
                  "alreadyRedacted": {"api_key": "[REDACTED]"},
                  "preserved": {"model": "gpt-4", "note": "普通内容", "name": "张三"}
                }
                """;

        String masked = AgentRunTraceCredentialMasker.mask("PROMPT", input, List.of());
        JsonNode root = MAPPER.readTree(masked);

        assertEquals("你是金融助手", root.at("/messages/0/content").asText());
        JsonNode auth = root.get("auth");
        List<String> sensitiveFields = List.of(
                "authorization", "proxy-authorization", "x-api-key", "api-key", "x-auth-token",
                "cookie", "set-cookie", "password", "passwd", "secret", "client_secret",
                "private_key", "credential", "credentials", "access_token", "refresh_token",
                "auth_token", "bearer_token", "id_token", "session_token", "csrf_token",
                "openai_api_key", "access_key", "access_key_id", "x-amz-security-token",
                "apiKey", "sessionToken", "my_custom_token");
        for (String field : sensitiveFields) {
            assertEquals(REDACTED, auth.get(field).asText(), "字段应替换为占位符: " + field);
        }
        assertEquals(REDACTED, root.at("/listValues/0/password").asText());
        assertEquals(REDACTED, root.at("/listValues/1/0").asText());
        assertEquals(REDACTED, root.at("/alreadyRedacted/api_key").asText());
        assertEquals("gpt-4", root.at("/preserved/model").asText());
        assertEquals("普通内容", root.at("/preserved/note").asText());
        assertEquals("张三", root.at("/preserved/name").asText());
        assertFalse(masked.contains("bearer-value-001"));
        assertFalse(masked.contains("credentials-nested-value-014"));
        assertFalse(masked.contains("password-value-008"));
        assertFalse(masked.contains("custom-token-value-028"));
        assertFalse(masked.contains("sk-1234567890abcdef"));
    }

    @Test
    void structuredJsonRootArrayAndNonStringValuesAreMasked() throws Exception {
        String input = "[{\"api_key\": 12345}, {\"password\": {\"nested\": \"value\"}}, "
                + "{\"token\": [\"a\", \"b\"]}, {\"note\": \"ok\"}]";

        String masked = AgentRunTraceCredentialMasker.mask("TOOL_PARAMS", input, List.of());
        JsonNode root = MAPPER.readTree(masked);

        assertEquals(REDACTED, root.get(0).get("api_key").asText());
        assertEquals(REDACTED, root.get(1).get("password").asText());
        assertEquals(REDACTED, root.get(2).get("token").asText());
        assertEquals("ok", root.get(3).get("note").asText());
    }

    @Test
    void structuredJsonUsageCountersAreNotMasked() throws Exception {
        String input = """
                {
                  "api_key": "must-be-redacted",
                  "prompt_tokens": 10,
                  "completion_tokens": 20,
                  "total_tokens": 30,
                  "input_tokens": 40,
                  "output_tokens": 50,
                  "cached_tokens": 60,
                  "reasoning_tokens": 70,
                  "thinking_tokens": 71,
                  "max_tokens": 80,
                  "max_completion_tokens": 90,
                  "token_count": 100,
                  "tokens": 110,
                  "prompt_token": 111,
                  "completion_token": 112,
                  "total_token": 113,
                  "token_usage": {"total": 120},
                  "cache_read_input_tokens": 130,
                  "tokens_used": 140,
                  "token_limit": 150,
                  "usage": {"prompt_tokens": 1, "completion_tokens": 2, "total_tokens": 3},
                  "usage_text": {"total_tokens": "456"}
                }
                """;

        String masked = AgentRunTraceCredentialMasker.mask("TOOL_PARAMS", input, List.of());
        JsonNode root = MAPPER.readTree(masked);

        assertEquals(REDACTED, root.get("api_key").asText());
        assertEquals(10, root.get("prompt_tokens").asInt());
        assertEquals(20, root.get("completion_tokens").asInt());
        assertEquals(30, root.get("total_tokens").asInt());
        assertEquals(40, root.get("input_tokens").asInt());
        assertEquals(50, root.get("output_tokens").asInt());
        assertEquals(60, root.get("cached_tokens").asInt());
        assertEquals(70, root.get("reasoning_tokens").asInt());
        assertEquals(71, root.get("thinking_tokens").asInt());
        assertEquals(80, root.get("max_tokens").asInt());
        assertEquals(90, root.get("max_completion_tokens").asInt());
        assertEquals(100, root.get("token_count").asInt());
        assertEquals(110, root.get("tokens").asInt());
        assertEquals(111, root.get("prompt_token").asInt());
        assertEquals(112, root.get("completion_token").asInt());
        assertEquals(113, root.get("total_token").asInt());
        assertEquals(120, root.at("/token_usage/total").asInt());
        assertEquals(130, root.get("cache_read_input_tokens").asInt());
        assertEquals(140, root.get("tokens_used").asInt());
        assertEquals(150, root.get("token_limit").asInt());
        assertEquals(1, root.at("/usage/prompt_tokens").asInt());
        assertEquals(2, root.at("/usage/completion_tokens").asInt());
        assertEquals(3, root.at("/usage/total_tokens").asInt());
        assertEquals("456", root.at("/usage_text/total_tokens").asText());
    }

    @Test
    void usageNumericLeavesStayButCredentialsInsideUsageContainersAreMasked() throws Exception {
        String input = """
                {
                  "usage": {
                    "prompt_tokens": 10,
                    "completion_tokens": 20,
                    "total_tokens": 30,
                    "api_key": "usage-api-key-secret",
                    "token": "usage-token-secret",
                    "billing": {"client_secret": "usage-nested-client-secret"},
                    "details": [
                      {"cached_tokens": 4, "password": "usage-list-password-secret"},
                      [{"refresh_token": "usage-deep-array-secret"}]
                    ]
                  },
                  "token_usage": {"total": 120, "access_token": "token-usage-access-secret"},
                  "usage_numbers": {"note": "普通文本", "nested": {"input_tokens": 40, "secret": "usage-nested-secret"}}
                }
                """;

        String masked = AgentRunTraceCredentialMasker.mask("TOOL_PARAMS", input, List.of());
        JsonNode root = MAPPER.readTree(masked);

        assertEquals(10, root.at("/usage/prompt_tokens").asInt());
        assertEquals(20, root.at("/usage/completion_tokens").asInt());
        assertEquals(30, root.at("/usage/total_tokens").asInt());
        assertEquals(REDACTED, root.at("/usage/api_key").asText());
        assertEquals(REDACTED, root.at("/usage/token").asText());
        assertEquals(REDACTED, root.at("/usage/billing/client_secret").asText());
        assertEquals(4, root.at("/usage/details/0/cached_tokens").asInt());
        assertEquals(REDACTED, root.at("/usage/details/0/password").asText());
        assertEquals(REDACTED, root.at("/usage/details/1/0/refresh_token").asText());
        assertEquals(120, root.at("/token_usage/total").asInt());
        assertEquals(REDACTED, root.at("/token_usage/access_token").asText());
        assertEquals(40, root.at("/usage_numbers/nested/input_tokens").asInt());
        assertEquals("普通文本", root.at("/usage_numbers/note").asText());
        assertEquals(REDACTED, root.at("/usage_numbers/nested/secret").asText());
        for (String secret : List.of("usage-api-key-secret", "usage-token-secret",
                "usage-nested-client-secret", "usage-list-password-secret", "usage-deep-array-secret",
                "token-usage-access-secret", "usage-nested-secret")) {
            assertFalse(masked.contains(secret), "用量容器内凭据不应保留明文: " + secret);
        }
    }

    @Test
    void longQuotedValuesAreMaskedOnDefaultStackWithoutTouchingSurroundings() throws Exception {
        String longValue = "a".repeat(100_000);
        String doubleQuoted = "note=keep password=\"" + longValue + "\" tail=keep";
        String singleQuoted = "note=keep api_key='" + longValue + "' tail=keep";
        String unclosedDouble = "note=keep secret=\"" + longValue;
        String unclosedSingle = "note=keep secret='" + longValue;

        assertEquals("note=keep password=\"[REDACTED]\" tail=keep",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT", doubleQuoted));
        assertEquals("note=keep api_key='[REDACTED]' tail=keep",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT", singleQuoted));
        assertEquals("note=keep secret=\"[REDACTED]",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT", unclosedDouble));
        assertEquals("note=keep secret='[REDACTED]",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT", unclosedSingle));
    }

    @Test
    void escapedQuotesInsideQuotedValuesAreMaskedAndKeepTrailingText() throws Exception {
        // 值内出现反斜杠转义引号时，匹配必须越过转义对，不能停在反斜杠处漏遮后面的内容，
        // 也不能把引号后的普通文本一起吃进替换范围。
        assertEquals("note=keep password=\"[REDACTED]\" tail=keep",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT",
                        "note=keep password=\"abc\\\"def\" tail=keep"));
        assertEquals("note=keep api_key='[REDACTED]' tail=keep",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT",
                        "note=keep api_key='abc\\'def' tail=keep"));
        assertEquals("note=keep secret=\"[REDACTED]",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT",
                        "note=keep secret=\"abc\\\"def"));
        assertEquals("note=keep secret='[REDACTED]",
                maskOnNewThreadWithDefaultStack("MODEL_OUTPUT",
                        "note=keep secret='abc\\'def"));
    }

    @Test
    void thousandsOfEscapedQuotesFailClosedToWholePlaceholder() throws Exception {
        // 已知限制：单个引号值内连续转义对极多时，正则递归深度随转义对数量增长，
        // 默认栈下会抛 StackOverflowError；此时按既有失败处理整条返回 [REDACTED]，不泄露明文。
        String escaped = "\\\"".repeat(50_000);
        String input = "note=keep password=\"" + escaped + "\" tail=keep";
        MaskResult result = maskWithResultOnNewThread("MODEL_OUTPUT", input);

        assertTrue(result.failed(), "极多转义对触发栈溢出时应走失败路径");
        assertEquals("[REDACTED]", result.content(), "失败路径整条替换为占位符，不能返回原文");
    }

    private static String maskOnNewThreadWithDefaultStack(String contentType, String content) throws Exception {
        MaskResult masked = maskWithResultOnNewThread(contentType, content);
        assertFalse(masked.failed(), "长值脱敏不应因栈溢出回落为整体占位符");
        return masked.content();
    }

    private static MaskResult maskWithResultOnNewThread(String contentType, String content) throws Exception {
        AtomicReference<MaskResult> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                result.set(AgentRunTraceCredentialMasker.maskWithResult(contentType, content, List.of()));
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "masker-long-value-test");
        // 不显式设置栈大小：使用平台默认栈，确保长引号值不会在各正则匹配中递归过深导致 StackOverflowError。
        thread.start();
        thread.join(30_000L);
        assertFalse(thread.isAlive(), "长值脱敏应在超时前完成");
        assertNull(failure.get(), () -> "长值脱敏不应向线程外抛异常: " + failure.get());
        MaskResult masked = result.get();
        assertNotNull(masked, "长值脱敏应返回结果");
        return masked;
    }

    @Test
    void rawHttpMasksHeadersUrlQueryAndJsonBodies() throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode request = root.putObject("request");
        request.put("url", "https://api.example.com/v1/chat?api_key=url-api-secret"
                + "&model=gpt-4&access_token=url-token-secret&secret=url-secret-value"
                + "&password=url-password&key=url-key-value&monkey=banana#frag");
        request.put("method", "POST");
        ObjectNode reqHeaders = request.putObject("headers");
        reqHeaders.put("Authorization", "Bearer header-bearer-secret");
        reqHeaders.put("Proxy-Authorization", "Basic header-basic-secret");
        reqHeaders.put("X-Api-Key", "header-xapi-secret");
        reqHeaders.put("api-key", "header-api-key-secret");
        reqHeaders.put("Cookie", "session=cookie-secret");
        reqHeaders.put("X-Auth-Token", "header-xauth-secret");
        reqHeaders.put("Content-Type", "application/json");
        reqHeaders.put("X-Request-Id", "req-123");

        ObjectNode reqBody = MAPPER.createObjectNode();
        reqBody.put("model", "gpt-4");
        reqBody.put("api_key", "body-api-secret");
        reqBody.putObject("nested").put("password", "body-password-secret").put("total_tokens", 123);
        reqBody.put("prompt_tokens", 45);
        reqBody.put("name", "张三");
        reqBody.put("phone", "13800138000");
        ObjectNode holding = reqBody.putArray("holdings").addObject();
        holding.put("symbol", "600519");
        holding.put("quantity", 100);
        holding.put("price", 1688.50);
        holding.put("trade_date", "2026-12-19");
        request.put("body", MAPPER.writeValueAsString(reqBody));

        ObjectNode response = root.putObject("response");
        response.put("statusCode", 200);
        ObjectNode respHeaders = response.putObject("headers");
        respHeaders.put("Set-Cookie", "session=resp-cookie-secret; HttpOnly");
        respHeaders.put("Content-Type", "application/json");
        respHeaders.put("X-Request-Id", "resp-123");

        ObjectNode respBody = MAPPER.createObjectNode();
        respBody.put("id", "chatcmpl-1");
        ObjectNode choice = respBody.putArray("choices").addObject();
        choice.putObject("message").put("role", "assistant").put("content", "回答内容，内含令牌 " + JWT);
        ObjectNode usage = respBody.putObject("usage");
        usage.put("prompt_tokens", 45);
        usage.put("completion_tokens", 10);
        usage.put("total_tokens", 55);
        respBody.putObject("debug").put("id_token", "resp-id-token-secret");
        response.put("body", MAPPER.writeValueAsString(respBody));

        String input = MAPPER.writeValueAsString(root);
        String masked = AgentRunTraceCredentialMasker.mask("RAW_HTTP", input, List.of());
        JsonNode out = MAPPER.readTree(masked);

        assertEquals("https://api.example.com/v1/chat?api_key=[REDACTED]&model=gpt-4"
                + "&access_token=[REDACTED]&secret=[REDACTED]&password=[REDACTED]"
                + "&key=[REDACTED]&monkey=banana#frag", out.at("/request/url").asText());
        assertEquals("POST", out.at("/request/method").asText());
        assertEquals(REDACTED, out.at("/request/headers/Authorization").asText());
        assertEquals(REDACTED, out.at("/request/headers/Proxy-Authorization").asText());
        assertEquals(REDACTED, out.at("/request/headers/X-Api-Key").asText());
        assertEquals(REDACTED, out.at("/request/headers/api-key").asText());
        assertEquals(REDACTED, out.at("/request/headers/Cookie").asText());
        assertEquals(REDACTED, out.at("/request/headers/X-Auth-Token").asText());
        assertEquals("application/json", out.at("/request/headers/Content-Type").asText());
        assertEquals("req-123", out.at("/request/headers/X-Request-Id").asText());

        JsonNode outReqBody = MAPPER.readTree(out.at("/request/body").asText());
        assertEquals("gpt-4", outReqBody.get("model").asText());
        assertEquals(REDACTED, outReqBody.get("api_key").asText());
        assertEquals(REDACTED, outReqBody.at("/nested/password").asText());
        assertEquals(123, outReqBody.at("/nested/total_tokens").asInt());
        assertEquals(45, outReqBody.get("prompt_tokens").asInt());
        assertEquals("张三", outReqBody.get("name").asText());
        assertEquals("13800138000", outReqBody.get("phone").asText());
        assertEquals("600519", outReqBody.at("/holdings/0/symbol").asText());
        assertEquals(100, outReqBody.at("/holdings/0/quantity").asInt());
        assertEquals(0, outReqBody.at("/holdings/0/price").decimalValue().compareTo(new BigDecimal("1688.5")));
        assertEquals("2026-12-19", outReqBody.at("/holdings/0/trade_date").asText());

        assertEquals(200, out.at("/response/statusCode").asInt());
        assertEquals(REDACTED, out.at("/response/headers/Set-Cookie").asText());
        assertEquals("application/json", out.at("/response/headers/Content-Type").asText());
        assertEquals("resp-123", out.at("/response/headers/X-Request-Id").asText());

        JsonNode outRespBody = MAPPER.readTree(out.at("/response/body").asText());
        assertEquals("chatcmpl-1", outRespBody.get("id").asText());
        assertEquals("回答内容，内含令牌 [REDACTED]", outRespBody.at("/choices/0/message/content").asText());
        assertEquals(45, outRespBody.at("/usage/prompt_tokens").asInt());
        assertEquals(10, outRespBody.at("/usage/completion_tokens").asInt());
        assertEquals(55, outRespBody.at("/usage/total_tokens").asInt());
        assertEquals(REDACTED, outRespBody.at("/debug/id_token").asText());

        List<String> secretValues = List.of(
                "url-api-secret", "url-token-secret", "url-secret-value", "url-password", "url-key-value",
                "header-bearer-secret", "header-basic-secret", "header-xapi-secret", "header-api-key-secret",
                "cookie-secret", "header-xauth-secret", "body-api-secret", "body-password-secret",
                "resp-cookie-secret", "resp-id-token-secret", JWT);
        for (String secret : secretValues) {
            assertFalse(masked.contains(secret), "输出不应包含明文: " + secret);
        }
    }

    @Test
    void rawHttpListValuedSensitiveHeaderIsReplacedAsWhole() throws Exception {
        String input = "{\"request\":{\"url\":\"https://api.test/v1\",\"headers\":{"
                + "\"Authorization\":[\"Bearer first-secret\",\"Bearer second-secret\"],"
                + "\"X-Trace\":\"trace-1\"}},\"response\":{\"statusCode\":200,\"headers\":{},\"body\":\"\"}}";

        String masked = AgentRunTraceCredentialMasker.mask("RAW_HTTP", input, List.of());
        JsonNode out = MAPPER.readTree(masked);

        assertEquals(REDACTED, out.at("/request/headers/Authorization").asText());
        assertEquals("trace-1", out.at("/request/headers/X-Trace").asText());
        assertFalse(masked.contains("first-secret"));
        assertFalse(masked.contains("second-secret"));
    }

    @Test
    void rawHttpMasksNonJsonBodiesAndInvalidRawHttpFallsBackToTextRules() throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode request = root.putObject("request");
        request.put("url", "https://api.test/v1");
        request.put("method", "POST");
        request.putObject("headers").put("Content-Type", "text/plain");
        request.put("body", "curl -H \"Authorization: Bearer plain-bearer-secret\"\n"
                + "https://api.test/v1?token=plain-url-secret\n"
                + "password=\"plain-password-secret\"\n"
                + "jwt=" + JWT);
        ObjectNode response = root.putObject("response");
        response.put("statusCode", 500);
        response.putObject("headers");
        response.put("body", "plain response with AKIAIOSFODNN7EXAMPLE and tail");

        String masked = AgentRunTraceCredentialMasker.mask("RAW_HTTP", MAPPER.writeValueAsString(root), List.of());
        JsonNode out = MAPPER.readTree(masked);
        String outRequestBody = out.at("/request/body").asText();
        String outResponseBody = out.at("/response/body").asText();

        assertFalse(outRequestBody.contains("plain-bearer-secret"));
        assertFalse(outRequestBody.contains("plain-url-secret"));
        assertFalse(outRequestBody.contains("plain-password-secret"));
        assertFalse(outRequestBody.contains(JWT));
        assertTrue(outRequestBody.contains(REDACTED));
        assertTrue(outRequestBody.contains("https://api.test/v1?token=[REDACTED]"));
        assertFalse(outResponseBody.contains("AKIAIOSFODNN7EXAMPLE"));
        assertTrue(outResponseBody.contains(REDACTED));
        assertTrue(outResponseBody.contains("plain response with"));
    }

    @Test
    void rawHttpInvalidJsonFallbackAndTruncatedBodyAreStillMasked() throws Exception {
        String invalidRaw = "{broken-json\n"
                + "https://api.test/v1?token=raw-url-secret\n"
                + "Authorization: Bearer raw-bearer-secret\n"
                + "jwt=" + JWT;
        String maskedInvalid = AgentRunTraceCredentialMasker.mask("RAW_HTTP", invalidRaw, List.of());
        assertFalse(maskedInvalid.contains("raw-url-secret"));
        assertFalse(maskedInvalid.contains("raw-bearer-secret"));
        assertFalse(maskedInvalid.contains(JWT));
        assertTrue(maskedInvalid.contains("https://api.test/v1?token=[REDACTED]"));
        assertTrue(maskedInvalid.contains("Authorization: [REDACTED]"));

        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode request = root.putObject("request");
        request.put("url", "https://api.test/v1");
        request.put("method", "POST");
        request.putObject("headers");
        request.put("body", "{\"api_key\": \"body-secret-truncated");
        ObjectNode response = root.putObject("response");
        response.put("statusCode", 200);
        response.putObject("headers");
        response.put("body", "");

        String maskedRoot = AgentRunTraceCredentialMasker.mask("RAW_HTTP", MAPPER.writeValueAsString(root), List.of());
        assertFalse(maskedRoot.contains("body-secret-truncated"));
        assertTrue(maskedRoot.contains(REDACTED));
    }

    @Test
    void freeTextMasksBearerBasicHeadersAssignmentsAndUrlParams() {
        String input = "Bearer bearer-secret-123456\n"
                + "Basic dXNlcjpwYXNz\n"
                + "Authorization: Bearer auth-header-secret\n"
                + "Cookie: session=cookie-secret-value\n"
                + "X-Api-Key: x-api-header-secret\n"
                + "password=\"double-quoted-secret\"\n"
                + "api_key: 'single-quoted-secret'\n"
                + "token=unquoted-secret-value\n"
                + "\"access_token\": \"json-style-secret\"\n"
                + "secret=\"unclosed-quoted-secret\n"
                + "https://api.test/v1?api_key=url-secret-value&foo=1&token=url-token-secret#frag\n"
                + "https://api.test/v2?key=url-key-value&monkey=banana\n"
                + "prefix sk-abcdefghijklmnopqrstuvwx suffix\n"
                + "jwt " + JWT + " end\n"
                + "姓名：张三\n"
                + "电话：13800138000";

        String masked = AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", input, List.of());

        assertTrue(masked.contains("Bearer [REDACTED]"));
        assertTrue(masked.contains("Basic [REDACTED]"));
        assertTrue(masked.contains("Authorization: [REDACTED]"));
        assertTrue(masked.contains("Cookie: [REDACTED]"));
        assertTrue(masked.contains("X-Api-Key: [REDACTED]"));
        assertTrue(masked.contains("password=\"[REDACTED]\""));
        assertTrue(masked.contains("api_key: '[REDACTED]'"));
        assertTrue(masked.contains("token=[REDACTED]"));
        assertTrue(masked.contains("\"access_token\": \"[REDACTED]\""));
        assertTrue(masked.contains("secret=\"[REDACTED]"));
        assertTrue(masked.contains("https://api.test/v1?api_key=[REDACTED]&foo=1&token=[REDACTED]#frag"));
        assertTrue(masked.contains("https://api.test/v2?key=[REDACTED]&monkey=banana"));
        assertTrue(masked.contains("prefix [REDACTED] suffix"));
        assertTrue(masked.contains("jwt [REDACTED] end"));
        assertTrue(masked.contains("姓名：张三"));
        assertTrue(masked.contains("电话：13800138000"));
        for (String secret : List.of("bearer-secret-123456", "dXNlcjpwYXNz", "auth-header-secret",
                "cookie-secret-value", "x-api-header-secret", "double-quoted-secret", "single-quoted-secret",
                "unquoted-secret-value", "json-style-secret", "unclosed-quoted-secret", "url-secret-value",
                "url-token-secret", "url-key-value", "sk-abcdefghijklmnopqrstuvwx", JWT)) {
            assertFalse(masked.contains(secret), "输出不应包含明文: " + secret);
        }
        // 字段名必须保留，只替换值。
        assertTrue(masked.contains("Authorization:"));
        assertTrue(masked.contains("password="));
        assertTrue(masked.contains("api_key:"));
        assertTrue(masked.contains("secret="));
    }

    @Test
    void freeTextMasksCommonCredentialPrefixesAndJwt() {
        List<String> tokens = List.of(
                "sk-abcdefghijklmnop",
                "sk_live_abcdefghijklmnop",
                "ak_1234567890abcdef",
                "pk_1234567890abcdef",
                "rk_1234567890abcdef",
                "ghp_1234567890abcdefghij",
                "gho_1234567890abcdefghij",
                "xoxb_1234567890-abcdef",
                "ya29_1234567890abcdef",
                "AKIAIOSFODNN7EXAMPLE",
                "AIzaSyD-abcdefghijklmnopqrstuvwxyz",
                "github_pat_1234567890abcdefghij_klmnop",
                "glpat-1234567890abcdefghij");
        for (String token : tokens) {
            String input = "前 " + token + " 后";
            String masked = AgentRunTraceCredentialMasker.mask("TOOL_OUTPUT", input, List.of());
            assertEquals("前 [REDACTED] 后", masked, "应识别常见密钥形态: " + token);
        }

        assertEquals("jwt [REDACTED] end",
                AgentRunTraceCredentialMasker.mask("REASONING", "jwt " + JWT + " end", List.of()));
        assertEquals("{\"jwt\":\"[REDACTED]\"}",
                AgentRunTraceCredentialMasker.mask("REASONING", "{\"jwt\":\"" + JWT + "\"}", List.of()));

        // 形态不完整（不足三段）的不按 JWT 处理，避免误伤普通文本。
        String notJwtHeaderOnly = "eyJhbGciOiJIUzI1NiJ9";
        String notJwtTwoParts = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0";
        assertEquals(notJwtHeaderOnly,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", notJwtHeaderOnly, List.of()));
        assertEquals(notJwtTwoParts,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", notJwtTwoParts, List.of()));
    }

    @Test
    void jwtInsideStructuredPromptIsMasked() throws Exception {
        String input = "{\"messages\":[{\"role\":\"user\",\"content\":\"我的 JWT 是 " + JWT + "\"}]}";
        String masked = AgentRunTraceCredentialMasker.mask("PROMPT", input, List.of());
        JsonNode root = MAPPER.readTree(masked);

        assertEquals("我的 JWT 是 [REDACTED]", root.at("/messages/0/content").asText());
        assertFalse(masked.contains(JWT));
    }

    @Test
    void freeTextDoesNotMaskUsageCountersOrOrdinaryText() {
        String usageText = "usage: {\"prompt_tokens\": 10, \"completion_tokens\": 20, "
                + "\"total_tokens\": 30, \"input_tokens\": 40, \"output_tokens\": 50, "
                + "\"cached_tokens\": 60, \"reasoning_tokens\": 70, \"max_tokens\": 80, "
                + "\"max_completion_tokens\": 90, \"token_count\": 100, \"tokens\": 110}";
        assertEquals(usageText, AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", usageText, List.of()));

        String ordinary = "token 这个词出现在句子里，但没有赋值。\n"
                + "查询参数 key=value 不应被 URL 规则误伤。\n"
                + "SELECT symbol, quantity, price FROM portfolio_positions WHERE user_name = '张三';\n"
                + "def compute(price, quantity):\n    return price * quantity";
        assertEquals(ordinary, AgentRunTraceCredentialMasker.mask("TOOL_OUTPUT", ordinary, List.of()));
    }

    @Test
    void preservesPiiAndTradingDataInStructuredAndFreeText() throws Exception {
        String structured = """
                {
                  "api_key": "must-be-redacted",
                  "user": {
                    "name": "张三",
                    "id_card": "110101199001011234",
                    "phone": "13800138000",
                    "email": "zhangsan@example.com",
                    "address": "北京市朝阳区建国路88号"
                  },
                  "holdings": [
                    {"symbol": "600519", "name": "贵州茅台", "quantity": 100,
                     "cost_price": 1500.2500, "market_value": 168850.00, "account_no": "A123456789"}
                  ],
                  "trades": [
                    {"trade_id": "T202612190001", "symbol": "000001", "side": "BUY",
                     "quantity": 200, "price": 10.3500, "amount": 2070.00,
                     "trade_time": "2026-12-19T09:30:00+08:00"}
                  ]
                }
                """;
        String masked = AgentRunTraceCredentialMasker.mask("TOOL_PARAMS", structured, List.of());
        JsonNode originalRoot = MAPPER.readTree(structured);
        JsonNode maskedRoot = MAPPER.readTree(masked);

        assertEquals(REDACTED, maskedRoot.get("api_key").asText());
        assertEquals(originalRoot.get("user"), maskedRoot.get("user"));
        assertEquals(originalRoot.get("holdings"), maskedRoot.get("holdings"));
        assertEquals(originalRoot.get("trades"), maskedRoot.get("trades"));
        assertEquals(0, maskedRoot.at("/holdings/0/cost_price").decimalValue()
                .compareTo(new BigDecimal("1500.2500")));
        assertTrue(masked.contains("1500.2500"));
        assertTrue(masked.contains("10.3500"));
        assertFalse(masked.contains("must-be-redacted"));

        String freeText = "姓名：张三\n"
                + "证件号：110101199001011234\n"
                + "电话：13800138000\n"
                + "持仓：600519 贵州茅台 100 股 成本价 1500.2500 市值 168850.00\n"
                + "交易记录：T202612190001 BUY 000001 200 股 价格 10.3500 金额 2070.00";
        assertEquals(freeText, AgentRunTraceCredentialMasker.mask("TOOL_OUTPUT", freeText, List.of()));

        String mixed = "name=张三\nAuthorization: Bearer header-secret-value\nphone=13800138000";
        String mixedMasked = AgentRunTraceCredentialMasker.mask("TOOL_OUTPUT", mixed, List.of());
        assertTrue(mixedMasked.contains("name=张三"));
        assertTrue(mixedMasked.contains("phone=13800138000"));
        assertTrue(mixedMasked.contains("Authorization: [REDACTED]"));
        assertFalse(mixedMasked.contains("header-secret-value"));
    }

    @Test
    void existingRedactedPlaceholderAndUnchangedJsonFormattingArePreserved() {
        String prettyPlaceholder = "{\n  \"api_key\": \"[REDACTED]\",\n  \"note\": \"保留空白\"\n}";
        assertEquals(prettyPlaceholder,
                AgentRunTraceCredentialMasker.mask("PROMPT", prettyPlaceholder, List.of()));

        String prettyClean = "{\n  \"model\": \"gpt-4\",\n  \"messages\": [{\"role\": \"user\", \"content\": \"你好\"}]\n}";
        assertEquals(prettyClean, AgentRunTraceCredentialMasker.mask("PROMPT", prettyClean, List.of()));

        String alreadyMasked = "Already [REDACTED] and Bearer [REDACTED]\n"
                + "Authorization: [REDACTED]\n"
                + "password=[REDACTED]\n"
                + "?api_key=[REDACTED]&x=1";
        assertEquals(alreadyMasked,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", alreadyMasked, List.of()));
    }

    @Test
    void idempotentAcrossAllContentTypes() throws Exception {
        String secret = "plain_unprefixed_secret_2026";
        List<String> secrets = List.of(secret);

        String prompt = "{\"messages\":[{\"role\":\"user\",\"content\":\"使用 " + secret
                + " 和 " + JWT + " 以及 Authorization: Bearer abc123\"}],"
                + "\"password\":\"pw-value\",\"total_tokens\":12}";
        String toolParams = "{\"query\":\"select 1\",\"api_key\":\"tp-secret\",\"nested\":{\"token\":\""
                + "tk-string-value\"}}";
        ObjectNode raw = MAPPER.createObjectNode();
        ObjectNode rawRequest = raw.putObject("request");
        rawRequest.put("url", "https://api.test/v1?api_key=url-secret&x=1");
        rawRequest.put("method", "POST");
        rawRequest.putObject("headers")
                .put("Authorization", "Bearer raw-bearer-secret")
                .put("Content-Type", "application/json");
        rawRequest.put("body", "{\"password\":\"body-pw\",\"total_tokens\":5}");
        ObjectNode rawResponse = raw.putObject("response");
        rawResponse.put("statusCode", 200);
        rawResponse.putObject("headers").put("Set-Cookie", "s=1");
        rawResponse.put("body", "text " + secret + " " + JWT);
        String reasoning = "Authorization: Bearer r-secret\npassword=\"r-pw\"\n使用 " + secret + " 和 " + JWT
                + "\nsk-abcdefghijklmnop";
        String modelOutput = "Bearer m-secret\napi_key=model-secret-value\nhttps://api.test/v1?token=tok-secret#f\n"
                + JWT + "\n" + secret;
        String toolOutput = "tool output " + secret + " and jwt " + JWT
                + " and header Cookie: session=cookie-secret-value";

        List<String[]> samples = List.of(
                new String[]{"PROMPT", prompt},
                new String[]{"TOOL_PARAMS", toolParams},
                new String[]{"RAW_HTTP", MAPPER.writeValueAsString(raw)},
                new String[]{"REASONING", reasoning},
                new String[]{"MODEL_OUTPUT", modelOutput},
                new String[]{"TOOL_OUTPUT", toolOutput});

        for (String[] sample : samples) {
            String once = AgentRunTraceCredentialMasker.mask(sample[0], sample[1], secrets);
            String twice = AgentRunTraceCredentialMasker.mask(sample[0], once, secrets);
            assertEquals(once, twice, "重复脱敏应保持一致: " + sample[0]);
            assertFalse(once.contains(secret), "输出不应包含已知密钥值: " + sample[0]);
            assertFalse(once.contains(JWT), "输出不应包含 JWT: " + sample[0]);
            assertFalse(once.contains("[[REDACTED]]"), "不应重复包裹占位符: " + sample[0]);
        }
    }

    @Test
    void knownSecretValuesAreReplacedAnywhereEvenWithoutCommonPrefixAndAfterRotation() throws Exception {
        String secret = "plain_not_prefixed_secret_42";
        String prompt = "{\"messages\":[{\"role\":\"user\",\"content\":\"请用 " + secret
                + " 调用，并记录 JWT " + JWT + "\"}],\"meta\":{\"note\":\"继续保留\"}}";

        String maskedPrompt = AgentRunTraceCredentialMasker.mask("PROMPT", prompt, List.of(secret));
        JsonNode promptRoot = MAPPER.readTree(maskedPrompt);
        assertEquals("请用 [REDACTED] 调用，并记录 JWT [REDACTED]",
                promptRoot.at("/messages/0/content").asText());
        assertEquals("继续保留", promptRoot.at("/meta/note").asText());
        assertFalse(maskedPrompt.contains(secret));
        assertFalse(maskedPrompt.contains(JWT));

        String toolOutput = "工具输出包含 " + secret + " 和 JWT " + JWT + " 结束";
        String maskedTool = AgentRunTraceCredentialMasker.mask("TOOL_OUTPUT", toolOutput, List.of(secret));
        assertEquals("工具输出包含 [REDACTED] 和 JWT [REDACTED] 结束", maskedTool);

        String reasoning = "思考过程引用 " + secret;
        assertEquals("思考过程引用 [REDACTED]",
                AgentRunTraceCredentialMasker.mask("REASONING", reasoning, List.of(secret)));

        ObjectNode raw = MAPPER.createObjectNode();
        ObjectNode rawRequest = raw.putObject("request");
        rawRequest.put("url", "https://api.test/v1/" + secret + "?x=1");
        rawRequest.put("method", "GET");
        rawRequest.putObject("headers");
        rawRequest.put("body", "");
        ObjectNode response = raw.putObject("response");
        response.put("statusCode", 200);
        response.putObject("headers");
        response.put("body", "响应体包含 " + secret);
        String maskedRaw = AgentRunTraceCredentialMasker.mask("RAW_HTTP", MAPPER.writeValueAsString(raw),
                List.of(secret));
        assertFalse(maskedRaw.contains(secret));
        JsonNode rawOut = MAPPER.readTree(maskedRaw);
        assertEquals("https://api.test/v1/[REDACTED]?x=1", rawOut.at("/request/url").asText());
        assertEquals("响应体包含 [REDACTED]", rawOut.at("/response/body").asText());

        // 轮换场景：无状态，每次调用按传入集合替换；旧值不会残留到下一次调用。
        String oldSecret = "oldrotatedsecret001";
        String newSecret = "newrotatedsecret002";
        String rotationContent = "旧密钥=" + oldSecret + "，新密钥=" + newSecret;
        String withOld = AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", rotationContent,
                List.of(oldSecret));
        assertTrue(withOld.contains("旧密钥=[REDACTED]"));
        assertTrue(withOld.contains("新密钥=" + newSecret));
        String withNew = AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", rotationContent,
                List.of(newSecret));
        assertTrue(withNew.contains("旧密钥=" + oldSecret));
        assertTrue(withNew.contains("新密钥=[REDACTED]"));
        assertEquals(rotationContent,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", rotationContent, List.of()));
        assertEquals(rotationContent,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", rotationContent, null));
    }

    @Test
    void knownSecretValueFilteringAndOverlapHandling() {
        String content = "seven abcdefg | eight abcdefgh | blank   | empty";
        List<String> rawSecrets = Arrays.asList(null, "", "   ", "abcdefg", "abcdefgh");
        String masked = AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", content, rawSecrets);
        assertTrue(masked.contains("seven abcdefg"));
        assertTrue(masked.contains("eight [REDACTED]"));
        assertTrue(masked.contains("blank   | empty"));
        assertFalse(masked.contains("eight abcdefgh"));

        assertEquals(content,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", content, Arrays.asList(null, "  ", "1234567")));
        String paddedShort = "before    1234567    after";
        assertEquals(paddedShort,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", paddedShort, List.of("    1234567    ")));
        assertEquals(content,
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", content, Collections.emptyList()));

        // 重叠密钥：长值优先整体替换，不能先替换短值导致长值尾部残留。
        assertEquals("x [REDACTED] y",
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", "x abcdef123456 y",
                        List.of("abcdef12", "abcdef123456")));

        // 含正则特殊字符的密钥按字面量整段替换。
        String metaSecret = "a.b*c+d?e[f]";
        assertEquals("v [REDACTED] v",
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", "v " + metaSecret + " v",
                        List.of(metaSecret)));

        // 与占位符本身重叠的“密钥”被跳过，避免把 [REDACTED] 拆开替换。
        assertEquals("keep [REDACTED] here",
                AgentRunTraceCredentialMasker.maskKnownSecretValues("keep [REDACTED] here", List.of("REDACTED")));
        assertEquals("keep [REDACTED] here",
                AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", "keep [REDACTED] here", List.of("REDACTED")));
        assertEquals("x [REDACTED] y",
                AgentRunTraceCredentialMasker.maskKnownSecretValues("x plain-secret-value y",
                        List.of("plain-secret-value")));
    }

    @Test
    void pluralCredentialKeysAreMaskedWhileUsageTokenCountersStay() throws Exception {
        String input = "{\"apiKeys\":[\"plain-key-a\",\"plain-key-b\"],"
                + "\"access_tokens\":[\"at-a\"],"
                + "\"cookies\":{\"sid\":\"cookie-a\"},"
                + "\"secrets\":[\"sec-a\"],"
                + "\"private_keys\":{\"k\":\"v\"},"
                + "\"authorization\":\"Bearer abc\","
                + "\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3,"
                + "\"input_tokens\":4,\"output_tokens\":5,\"cached_tokens\":6,"
                + "\"reasoning_tokens\":7,\"cache_read_input_tokens\":8,"
                + "\"tokens\":9,\"max_tokens\":10}";

        String masked = AgentRunTraceCredentialMasker.mask("TOOL_PARAMS", input, List.of());
        JsonNode root = MAPPER.readTree(masked);

        assertEquals(REDACTED, root.get("apiKeys").asText());
        assertEquals(REDACTED, root.get("access_tokens").asText());
        assertEquals(REDACTED, root.get("cookies").asText());
        assertEquals(REDACTED, root.get("secrets").asText());
        assertEquals(REDACTED, root.get("private_keys").asText());
        assertEquals(REDACTED, root.get("authorization").asText());
        assertEquals(1, root.get("prompt_tokens").asInt());
        assertEquals(2, root.get("completion_tokens").asInt());
        assertEquals(3, root.get("total_tokens").asInt());
        assertEquals(4, root.get("input_tokens").asInt());
        assertEquals(5, root.get("output_tokens").asInt());
        assertEquals(6, root.get("cached_tokens").asInt());
        assertEquals(7, root.get("reasoning_tokens").asInt());
        assertEquals(8, root.get("cache_read_input_tokens").asInt());
        assertEquals(9, root.get("tokens").asInt());
        assertEquals(10, root.get("max_tokens").asInt());
        assertFalse(masked.contains("plain-key-a"));
        assertFalse(masked.contains("plain-key-b"));
        assertFalse(masked.contains("cookie-a"));
    }

    @Test
    void parseFailuresDegradeToTextRules() {
        String brokenPrompt = "{\"api_key\": \"truncated-secret";
        String maskedPrompt = AgentRunTraceCredentialMasker.mask("PROMPT", brokenPrompt, List.of());
        assertFalse(maskedPrompt.contains("truncated-secret"));
        assertTrue(maskedPrompt.contains(REDACTED));

        String plainPrompt = "Authorization: Bearer invalid-prompt-secret\njwt=" + JWT;
        String maskedPlainPrompt = AgentRunTraceCredentialMasker.mask("PROMPT", plainPrompt, List.of());
        assertFalse(maskedPlainPrompt.contains("invalid-prompt-secret"));
        assertFalse(maskedPlainPrompt.contains(JWT));
        assertTrue(maskedPlainPrompt.contains("Authorization: [REDACTED]"));

        String brokenParams = "not-json api_key=params-secret-value password: params-password-value";
        String maskedParams = AgentRunTraceCredentialMasker.mask("TOOL_PARAMS", brokenParams, List.of());
        assertFalse(maskedParams.contains("params-secret-value"));
        assertFalse(maskedParams.contains("params-password-value"));
        assertTrue(maskedParams.contains("api_key=[REDACTED]"));
        assertTrue(maskedParams.contains("password: [REDACTED]"));
    }

    @Test
    void emptyNullAndUnknownContentTypeInputs() {
        assertNull(AgentRunTraceCredentialMasker.mask("PROMPT", null, List.of("secret12345")));
        assertNull(AgentRunTraceCredentialMasker.mask("RAW_HTTP", null));
        assertNull(AgentRunTraceCredentialMasker.maskWithResult("MODEL_OUTPUT", null, List.of()).content());
        assertFalse(AgentRunTraceCredentialMasker.maskWithResult("MODEL_OUTPUT", null, List.of()).failed());
        assertEquals("", AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT", "", List.of("secret12345")));
        assertEquals("", AgentRunTraceCredentialMasker.mask("RAW_HTTP", ""));
        assertEquals("   \n\t", AgentRunTraceCredentialMasker.mask("REASONING", "   \n\t"));
        assertNull(AgentRunTraceCredentialMasker.maskKnownSecretValues(null, List.of("secret12345")));
        assertEquals("纯文本", AgentRunTraceCredentialMasker.maskKnownSecretValues("纯文本", null));

        assertEquals("Bearer [REDACTED]",
                AgentRunTraceCredentialMasker.mask(null, "Bearer abcdefgh", List.of()));
        assertEquals("Bearer [REDACTED]",
                AgentRunTraceCredentialMasker.mask("model_output", "Bearer abcdefgh"));
        assertEquals("text", AgentRunTraceCredentialMasker.mask("UNKNOWN_TYPE", "text", null));
    }

    @Test
    void maskingDoesNotLogSecretValuesAndFailureIsConservative() {
        Logger rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        rootLogger.addAppender(appender);
        String knownSecret = "plain-log-check-secret-789";
        try {
            String masked = AgentRunTraceCredentialMasker.mask("MODEL_OUTPUT",
                    "Authorization: Bearer log-bearer-secret\npassword=log-password-secret\n"
                            + "known=" + knownSecret + "\n" + JWT,
                    List.of(knownSecret));
            assertFalse(masked.contains(knownSecret));
            assertFalse(masked.contains("log-bearer-secret"));
            assertFalse(masked.contains("log-password-secret"));
            assertFalse(masked.contains(JWT));
        } finally {
            rootLogger.detachAppender(appender);
            appender.stop();
        }
        for (ILoggingEvent event : appender.list) {
            String message = event.getFormattedMessage();
            if (message == null) {
                continue;
            }
            assertFalse(message.contains(knownSecret), "日志不应包含已知密钥值");
            assertFalse(message.contains("log-bearer-secret"), "日志不应包含敏感头值");
            assertFalse(message.contains("log-password-secret"), "日志不应包含密码值");
            assertFalse(message.contains(JWT), "日志不应包含 JWT");
        }

        // 模拟调用方传入的集合在遍历时抛异常：不向外抛，返回保守占位符并标记失败。
        AbstractCollection<String> brokenCollection = new AbstractCollection<>() {
            @Override
            public Iterator<String> iterator() {
                throw new IllegalStateException("模拟密钥集合读取失败");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        MaskResult result = AgentRunTraceCredentialMasker.maskWithResult(
                "MODEL_OUTPUT", "绝不能被返回的原文 secret-content", brokenCollection);
        assertTrue(result.failed());
        assertEquals(REDACTED, result.content());
        assertEquals(REDACTED, AgentRunTraceCredentialMasker.mask(
                "MODEL_OUTPUT", "绝不能被返回的原文 secret-content", brokenCollection));
        assertEquals(REDACTED, AgentRunTraceCredentialMasker.maskKnownSecretValues(
                "绝不能被返回的原文 secret-content", brokenCollection));
    }

    @Test
    void acceptancePromptAndToolOutputContainNeitherKnownSecretNorJwt() {
        String secret = "acceptance_known_secret_without_prefix_01";
        List<String> secrets = List.of(secret);
        String prompt = "{\"messages\":[{\"role\":\"system\",\"content\":\"system\","
                + "\"role\":\"user\",\"content\":\"预置密钥 " + secret + " 与 JWT " + JWT + "\"}]}";
        String toolOutput = "预置工具输出密钥=" + secret + "\n"
                + "Authorization: sk-abcdefghijklmnop\n"
                + "jwt:" + JWT;

        String maskedPrompt = AgentRunTraceCredentialMasker.mask("PROMPT", prompt, secrets);
        String maskedToolOutput = AgentRunTraceCredentialMasker.mask("TOOL_OUTPUT", toolOutput, secrets);

        List<String> outputs = List.of(maskedPrompt, maskedToolOutput);
        for (String output : outputs) {
            assertFalse(output.contains(secret), "提示词/工具输出脱敏结果不应命中已知密钥值");
            assertFalse(output.contains(JWT), "提示词/工具输出脱敏结果不应命中 JWT");
            assertTrue(output.contains(REDACTED));
        }
        List<String> hiddenTokens = new ArrayList<>();
        hiddenTokens.add(secret);
        hiddenTokens.add(JWT);
        hiddenTokens.add("sk-abcdefghijklmnop");
        for (String hidden : hiddenTokens) {
            assertTrue(outputs.stream().noneMatch(output -> output.contains(hidden)));
        }
    }
}
