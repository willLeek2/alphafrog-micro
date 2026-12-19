package world.willfrog.alphafrogmicro.domestic.fetch;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 执行侧 {@link FetchRedaction} 的脱敏测试。测试矩阵与控制面
 * {@code FetchTextSanitizerTest}、公共 {@code FetchSecretRedactorTest} 保持同一批输入，
 * 防止后续接入新数据源时两套规则漂移。
 */
class FetchRedactionTest {

    private static final String[][] CASES = {
            {"{\"token\":\"abc123\",\"symbol\":\"AAPL\"}",
                    "{\"token\":\"***\",\"symbol\":\"AAPL\"}"},
            {"{\"api-key\":\"key-1\",\"access_key\": \"key-2\",\"passwd\":\"pw1\",\"password\":\"pw2\",\"secret\":\"s1\",\"secret_key\":\"sk1\",\"client_secret\":\"cs1\"}",
                    "{\"api-key\":\"***\",\"access_key\": \"***\",\"passwd\":\"***\",\"password\":\"***\",\"secret\":\"***\",\"secret_key\":\"***\",\"client_secret\":\"***\"}"},
            {"{\"token\":\"a\\\"b\"}",
                    "{\"token\":\"***\"}"},
            {"https://api.tushare.pro/data?api_name=daily&token=tu-token-123&api-key=key-1&access_key=key-2&access-key=key-3&limit=10",
                    "https://api.tushare.pro/data?api_name=daily&token=***&api-key=***&access_key=***&access-key=***&limit=10"},
            {"request failed password=letmein; user=alice",
                    "request failed password=***; user=alice"},
            {"token: abc123, next",
                    "token: ***, next"},
            {"Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig",
                    "Authorization: ***"},
            {"Authorization: Token tiingo-secret-token",
                    "Authorization: ***"},
            {"authorization=Bearer abc.def",
                    "authorization=***"},
            {"X-API-Key: xkey-123",
                    "X-API-Key: ***"},
            {"{\"headers\":{\"Authorization\":\"Bearer abc.def\",\"X-API-Key\":\"xyz\"}}",
                    "{\"headers\":{\"Authorization\":\"***\",\"X-API-Key\":\"***\"}}"},
            {"password=\"two words\"",
                    "password=\"***\""},
            {"refresh_token=rt-1&client_secret=cs-1&accessToken=at-1&apiKey=ak-1",
                    "refresh_token=***&client_secret=***&accessToken=***&apiKey=***"},
            {"{\"symbol\":\"000001.SZ\",\"start_date\":\"20260101\",\"offset\":0}",
                    "{\"symbol\":\"000001.SZ\",\"start_date\":\"20260101\",\"offset\":0}"},
            {"token refresh completed; password policy updated; access key rotation done; the secretary will report",
                    "token refresh completed; password policy updated; access key rotation done; the secretary will report"},
            {"{\"token\":\"***\"}",
                    "{\"token\":\"***\"}"}
    };

    @Test
    void redactCoversSameMatrixAsControlSide() {
        for (String[] c : CASES) {
            assertEquals(c[1], FetchRedaction.redact(c[0]), "脱敏结果不符合预期，输入=" + c[0]);
        }
    }

    @Test
    void bearerAndTokenCredentialValuesAreFullyMasked() {
        String bearer = FetchRedaction.redact("Authorization: Bearer bearer-token-value");
        assertFalse(bearer.contains("bearer-token-value"), "Bearer 后面的令牌不能残留：" + bearer);
        assertEquals("Authorization: ***", bearer);

        String token = FetchRedaction.redact("Authorization: Token tiingo-token-value");
        assertFalse(token.contains("tiingo-token-value"), "Token 后面的令牌不能残留：" + token);
        assertEquals("Authorization: ***", token);
    }

    @Test
    void summarizeParamsRedactsJsonAndTruncates() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("token", "tu-token-123");
        params.put("api-key", "key-1");
        params.put("symbol", "000001.SZ");
        String summary = FetchRedaction.summarizeParams(params, 1000);
        assertFalse(summary.contains("tu-token-123"), summary);
        assertFalse(summary.contains("key-1"), summary);
        assertTrue(summary.contains("\"symbol\":\"000001.SZ\""), summary);

        String truncated = FetchRedaction.summarizeParams(params, 10);
        assertEquals(10, truncated.length());
    }

    @Test
    void redactAndTruncateAndNullHandling() {
        assertNull(FetchRedaction.redact(null));
        assertEquals("", FetchRedaction.redact(""));
        // 先脱敏再截断：token=secret-value 脱敏后是 token=***，不是把原名悄悄截断或原样保留
        assertEquals("token=***", FetchRedaction.redactAndTruncate("token=secret-value", 100));
        assertEquals("token=***", FetchRedaction.redactAndTruncate("token=secret-value", 9));
        assertEquals("tok", FetchRedaction.redactAndTruncate("token=secret-value", 3));
        assertNull(FetchRedaction.summarizeParams(null, 100));
    }
}
