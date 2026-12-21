package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 控制面 {@link FetchTextSanitizer} 的脱敏测试。测试矩阵与执行侧
 * {@code FetchRedactionTest}、公共 {@code FetchSecretRedactorTest} 使用同一批输入，
 * 保证两边规则一致。
 */
class FetchTextSanitizerTest {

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
    void redactCoversSameMatrixAsExecSide() {
        for (String[] c : CASES) {
            assertEquals(c[1], FetchTextSanitizer.redact(c[0]), "脱敏结果不符合预期，输入=" + c[0]);
        }
    }

    @Test
    void bearerAndTokenCredentialValuesAreFullyMasked() {
        String bearer = FetchTextSanitizer.redact("Authorization: Bearer bearer-token-value");
        assertFalse(bearer.contains("bearer-token-value"), "Bearer 后面的令牌不能残留：" + bearer);
        assertEquals("Authorization: ***", bearer);

        String token = FetchTextSanitizer.redact("Authorization: Token tiingo-token-value");
        assertFalse(token.contains("tiingo-token-value"), "Token 后面的令牌不能残留：" + token);
        assertEquals("Authorization: ***", token);
    }

    @Test
    void sanitizeRedactsBeforeTruncatingAndHandlesNullAndLimits() {
        String text = "prefix password=super-secret-value tail";
        String redacted = FetchTextSanitizer.sanitize(text, 1000);
        assertFalse(redacted.contains("super-secret-value"), redacted);
        assertTrue(redacted.contains("password=***"), redacted);

        // 截断发生在脱敏之后：脱敏结果 password=*** 只有 12 个字符，10 字符上限截成 password=*
        String shortText = FetchTextSanitizer.sanitize("password=super-secret-value", 10);
        assertEquals("password=*", shortText);
        assertFalse(shortText.contains("super"), shortText);

        assertNull(FetchTextSanitizer.redact(null));
        assertEquals("", FetchTextSanitizer.redact(""));
        assertNull(FetchTextSanitizer.sanitize(null, 100));
        assertNull(FetchTextSanitizer.sanitize("abc", 0));
        assertEquals("abc", FetchTextSanitizer.truncate("abc", 10));
        assertEquals("ab", FetchTextSanitizer.truncate("abc", 2));
    }
}
