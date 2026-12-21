package world.willfrog.alphafrogmicro.common.fetchcontrol;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 公共凭据脱敏规则的测试矩阵。执行侧 {@code FetchRedaction} 与控制面
 * {@code FetchTextSanitizer} 的测试类使用同一批输入，保证两边规则一致。
 */
class FetchSecretRedactorTest {

    /** 一份固定的“输入 -> 期望输出”矩阵，三处测试共用同一批内容。 */
    static List<String[]> cases() {
        return List.of(
                new String[]{"{\"token\":\"abc123\",\"symbol\":\"AAPL\"}",
                        "{\"token\":\"***\",\"symbol\":\"AAPL\"}"},
                new String[]{"{\"api-key\":\"key-1\",\"access_key\": \"key-2\",\"passwd\":\"pw1\",\"password\":\"pw2\",\"secret\":\"s1\",\"secret_key\":\"sk1\",\"client_secret\":\"cs1\"}",
                        "{\"api-key\":\"***\",\"access_key\": \"***\",\"passwd\":\"***\",\"password\":\"***\",\"secret\":\"***\",\"secret_key\":\"***\",\"client_secret\":\"***\"}"},
                new String[]{"{\"token\":\"a\\\"b\"}",
                        "{\"token\":\"***\"}"},
                new String[]{"https://api.tushare.pro/data?api_name=daily&token=tu-token-123&api-key=key-1&access_key=key-2&access-key=key-3&limit=10",
                        "https://api.tushare.pro/data?api_name=daily&token=***&api-key=***&access_key=***&access-key=***&limit=10"},
                new String[]{"request failed password=letmein; user=alice",
                        "request failed password=***; user=alice"},
                new String[]{"token: abc123, next",
                        "token: ***, next"},
                new String[]{"Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig",
                        "Authorization: ***"},
                new String[]{"Authorization: Token tiingo-secret-token",
                        "Authorization: ***"},
                new String[]{"authorization=Bearer abc.def",
                        "authorization=***"},
                new String[]{"X-API-Key: xkey-123",
                        "X-API-Key: ***"},
                new String[]{"{\"headers\":{\"Authorization\":\"Bearer abc.def\",\"X-API-Key\":\"xyz\"}}",
                        "{\"headers\":{\"Authorization\":\"***\",\"X-API-Key\":\"***\"}}"},
                new String[]{"password=\"two words\"",
                        "password=\"***\""},
                new String[]{"refresh_token=rt-1&client_secret=cs-1&accessToken=at-1&apiKey=ak-1",
                        "refresh_token=***&client_secret=***&accessToken=***&apiKey=***"},
                new String[]{"{\"symbol\":\"000001.SZ\",\"start_date\":\"20260101\",\"offset\":0}",
                        "{\"symbol\":\"000001.SZ\",\"start_date\":\"20260101\",\"offset\":0}"},
                new String[]{"token refresh completed; password policy updated; access key rotation done; the secretary will report",
                        "token refresh completed; password policy updated; access key rotation done; the secretary will report"},
                new String[]{"{\"token\":\"***\"}",
                        "{\"token\":\"***\"}"}
        );
    }

    @Test
    void redactsAllCredentialShapesWithoutOverRedactingNormalText() {
        for (String[] c : cases()) {
            assertEquals(c[1], FetchSecretRedactor.redact(c[0]),
                    "脱敏结果不符合预期，输入=" + c[0]);
        }
    }

    @Test
    void redactIsNullAndEmptySafe() {
        assertNull(FetchSecretRedactor.redact(null));
        assertEquals("", FetchSecretRedactor.redact(""));
    }
}
