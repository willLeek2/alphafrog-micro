package world.willfrog.agent.platform.display;

import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CredentialRedactorTest {

    private static final Pattern BEARER_VALUE = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._\\-+/=]+");
    private static final Pattern BASIC_VALUE = Pattern.compile("(?i)(basic\\s+)[A-Za-z0-9._\\-+/=]+");
    private static final String SECRET_KEY_PATTERN =
            "(?:api[_-]?key|x[_-]?api[_-]?key|openai[_-]?api[_-]?key|access[_-]?key"
                    + "|secret|client[_-]?secret|password|passwd|credential|credentials|authorization"
                    + "|proxy[_-]?authorization|token|access[_-]?token|refresh[_-]?token|auth[_-]?token"
                    + "|x[_-]?auth[_-]?token|bearer[_-]?token|id[_-]?token|session[_-]?token"
                    + "|private[_-]?key|csrf[_-]?token)";
    private static final Pattern SENSITIVE_HEADER_VALUE = Pattern.compile(
            "(?i)(\\b(?:authorization|proxy-authorization|cookie|set-cookie|x-api-key|api-key|x-auth-token)"
                    + "\\s*:\\s*)[^\\r\\n]*");
    private static final Pattern DOUBLE_QUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?\\s*[:=]\\s*\")((?:\\\\.|[^\"])*)\"");
    private static final Pattern SINGLE_QUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?\\s*[:=]\\s*')((?:\\\\.|[^'])*)'");
    private static final Pattern UNQUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?\\s*[:=]\\s*)(?![\"'])[^&;,\\r\\n]*");
    private static final Pattern URL_SECRET_PARAM = Pattern.compile(
            "(?i)([?&][^=&\\s]*(?:api_?key|secret|password|access_?token|token|key)[^=]*=)[^&#\\s]+");
    private static final Pattern CREDENTIAL_SHAPED = Pattern.compile(
            "(?i)\\b(sk|ak|pk|rk|ghp|xox[baprs]|ya29)_[A-Za-z0-9._\\-]{12,}\\b"
                    + "|\\bsk-[A-Za-z0-9._\\-]{12,}\\b"
                    + "|\\bAKIA[0-9A-Z]{16}\\b"
                    + "|\\bAIza[0-9A-Za-z_\\-]{20,}\\b"
                    + "|\\bgithub_pat_[A-Za-z0-9_]{20,}\\b");

    /** 基线网关 scrubString 的逐字拷贝，用来证明抽取后的共享组件输出一致。 */
    private static String legacyScrub(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String out = BEARER_VALUE.matcher(text).replaceAll("$1***REDACTED***");
        out = BASIC_VALUE.matcher(out).replaceAll("$1***REDACTED***");
        out = SENSITIVE_HEADER_VALUE.matcher(out).replaceAll("$1***REDACTED***");
        out = DOUBLE_QUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1***REDACTED***\"");
        out = SINGLE_QUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1***REDACTED***'");
        out = UNQUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1***REDACTED***");
        out = URL_SECRET_PARAM.matcher(out).replaceAll("$1***REDACTED***");
        return CREDENTIAL_SHAPED.matcher(out).replaceAll("***REDACTED***");
    }

    @Test
    void scrub_matchesLegacyOutputByteForByteOnSharedInputs() {
        List<String> inputs = List.of(
                "纯中文普通回答，没有凭证。",
                " Authorization: Bearer test-secret-token-123456 ",
                "使用 Basic dXNlcjpwYXNz 认证",
                "Header: authorization: Bearer abc\ncookie: session=abc123; theme=dark\n下一行",
                "{\"token\":\"abc def\",\"api_key\": 'single quoted',\"password\": 12345}",
                "https://api.test/v1?api_key=sk-secret&foo=1&token=abc#frag",
                "u=1&access_token=xyz&next=2",
                "sk-abcdefghijklmnopqrstuvwx 和 AKIA1234567890ABCDEF 与 ghp_abcdefghijklmnopqrstuvwx",
                "\n  保留首尾空白与换行  \n第二行",
                "\"access_token\": \"abc\\\"def\", \"x-auth-token\": \"value\"",
                "查询参数 key=value 不应被 URL 规则误伤",
                "普通文本包含 token 字样但不赋值",
                ""
        );
        for (String input : inputs) {
            assertEquals(legacyScrub(input), CredentialRedactor.scrub(input),
                    "mismatch for input=" + input);
        }
        assertEquals(null, CredentialRedactor.scrub(null));
    }

    @Test
    void scrub_preservesLeadingTrailingWhitespaceWithoutTrim() {
        String input = "  Bearer abc123  \n";
        String out = CredentialRedactor.scrub(input);
        assertTrue(out.startsWith("  Bearer "));
        assertTrue(out.endsWith("  \n"));
        assertEquals("  Bearer ***REDACTED***  \n", out);
    }

    @Test
    void safePrefix_holdsBackPossiblyIncompleteCredentialTail() {
        String text = "前文 Bearer test-sec";
        int hold = CredentialRedactor.safePrefixLength(text);
        assertEquals("前文 ".length(), hold);

        String completeWithTail = "前文 Bearer test-secret-123 后文";
        int secondHold = CredentialRedactor.safePrefixLength(completeWithTail);
        assertEquals(completeWithTail.length(), secondHold);
    }

    @Test
    void safePrefix_doesNotHoldInnocentWordEndingWithSafeLetter() {
        String text = "这是 webz";
        assertEquals(text.length(), CredentialRedactor.safePrefixLength(text));
    }

    @Test
    void trailingBackslashInUnclosedAssignment_isHeldThenMaskedAtFinish() {
        String text = "token=\"abc\\";
        assertEquals(0, CredentialRedactor.safePrefixLength(text));
        String prefixed = "前缀 " + text;
        assertEquals("前缀 ".length(), CredentialRedactor.safePrefixLength(prefixed));

        String finalText = CredentialRedactor.scrubFinal(text);
        assertFalse(finalText.contains("abc"));
        assertTrue(finalText.contains("***REDACTED***"));
        assertEquals("token=\"***REDACTED***", finalText);

        String summary = RuleBasedToolDisplaySummaryGenerator.finishText("结果 " + text);
        assertFalse(summary.contains("abc"));
        assertTrue(summary.contains("***REDACTED***"));
    }

    @Test
    void scrubFinal_masksUnclosedQuotedAssignmentsAndShapedFragments() {
        String out = CredentialRedactor.scrubFinal("token=\"abc def");
        assertFalse(out.contains("abc def"));
        assertTrue(out.contains("***REDACTED***"));

        String shaped = CredentialRedactor.scrubFinal("前缀 sk-abc");
        assertFalse(shaped.contains("sk-abc"));
        assertTrue(shaped.contains("***REDACTED***"));
    }

    @Test
    void safePrefix_completeCredentialFollowedByWhitespaceNeverSplitsCredential() {
        String base = "github_pat_11ABCDEFG0ABCDEFGHIJ_abcdefghijklmnopqrstuvw";
        for (String ending : List.of("x", "s", "token", "cookie", "secret", "password", "key", "abcd")) {
            String token = base + ending;
            for (String suffix : List.of("\n\n", " ")) {
                String pending = token + suffix;
                int cut = CredentialRedactor.safePrefixLength(pending);
                assertTrue(cut == 0 || cut >= token.length(),
                        "切点落在完整凭证内部：ending=" + ending + " cut=" + cut);
                String flushed = CredentialRedactor.scrub(pending.substring(0, cut));
                assertFalse(flushed.contains(ending) && !flushed.contains("REDACTED"),
                        "已发送前缀泄漏凭证尾段：ending=" + ending + " flushed=" + flushed);
                assertEquals("***REDACTED***" + suffix, streamWithRedaction(pending),
                        "拼接后的正文应整体脱敏：ending=" + ending);
            }
        }
    }

    @Test
    void safePrefix_completeCredentialFollowedByWhitespaceAndTextStreamsRedacted() {
        String base = "github_pat_11ABCDEFG0ABCDEFGHIJ_abcdefghijklmnopqrstuvw";
        for (String ending : List.of("x", "token", "secret", "password", "key")) {
            String text = "开头 " + base + ending + "\n\n后面的中文";
            assertEquals("开头 ***REDACTED***\n\n后面的中文", streamWithRedaction(text),
                    "ending=" + ending);
        }
    }

    /** 模拟 AnswerDeltaStream 的分帧冲刷：每次冲刷发送 scrub 后的安全前缀，结束时 scrubFinal 收尾。 */
    private static String streamWithRedaction(String text) {
        StringBuilder buffer = new StringBuilder();
        StringBuilder out = new StringBuilder();
        int chunkSize = 7;
        for (int i = 0; i < text.length(); i += chunkSize) {
            buffer.append(text, i, Math.min(text.length(), i + chunkSize));
            int cut = CredentialRedactor.safePrefixLength(buffer.toString());
            assertTrue(cut >= 0 && cut <= buffer.length());
            if (cut > 0) {
                out.append(CredentialRedactor.scrub(buffer.substring(0, cut)));
                buffer.delete(0, cut);
            }
        }
        out.append(CredentialRedactor.scrubFinal(buffer.toString()));
        return out.toString();
    }
}
