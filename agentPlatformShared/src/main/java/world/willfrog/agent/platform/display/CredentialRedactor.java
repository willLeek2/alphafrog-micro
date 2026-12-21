package world.willfrog.agent.platform.display;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 面向用户文本的凭证脱敏规则。
 *
 * <p>在既有网站网关脱敏规则基础上扩展覆盖 github_pat_（个人访问令牌前缀）等密钥形态：
 * 前七条规则沿用网关既有的写法与替换顺序，最后一条 {@code CREDENTIAL_SHAPED} 额外识别常见
 * 密钥形状字符串（如 github_pat_、sk-、ghp_、AKIA、AIza 等）；两边都不得裁剪首尾空白。
 * 网关与落库旧规则补齐这类密钥形态属于 V1.6 非阻断待办，不在本类修改范围内。</p>
 *
 * <p>除整段文本脱敏 {@link #scrub(String)} 外，还提供面向流式分帧的
 * {@link #safePrefixLength(String)}：只把末尾可能与后续字符拼成凭证的部分留在缓冲，
 * 其余确定安全的文本可以先发送。</p>
 */
public final class CredentialRedactor {

    public static final String REDACTION_TEXT = "***REDACTED***";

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

    /** 与上面整段规则对应的“尚未闭合”形态，用于结尾边界判断。 */
    private static final Pattern UNCLOSED_DOUBLE_QUOTED_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?\\s*[:=]\\s*\")(?:\\\\.|[^\"\\\\])*\\\\?$");
    private static final Pattern UNCLOSED_SINGLE_QUOTED_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?\\s*[:=]\\s*')(?:\\\\.|[^'\\\\])*\\\\?$");

    /** Bearer / Basic 关键词及其不完整尾部（后接可选空白）。 */
    private static final Pattern BEARER_BASIC_PARTIAL = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(?:bearer|beare|bear|bea|be|b|basic|basi|bas|ba)\\s*$");
    /** 常见密钥形状前缀加不完整令牌，匹配到文本末尾时说明还可能继续变长。 */
    private static final Pattern SHAPED_PARTIAL = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(?:sk-|sk_|ak_|pk_|rk_|ghp_|xox[baprs]_|ya29_|github_pat_)[A-Za-z0-9._\\-]*$"
                    + "|(?<![A-Za-z0-9_])(?:akia|aiza)[A-Za-z0-9_\\-]*$");

    /** 与 {@link #scrub(String)} 相同的整段匹配规则，用来判断切点是否落进一条已完整匹配的凭证。 */
    private static final List<Pattern> COMPLETE_MATCH_PATTERNS = List.of(
            BEARER_VALUE, BASIC_VALUE, SENSITIVE_HEADER_VALUE,
            DOUBLE_QUOTED_SECRET_ASSIGNMENT, SINGLE_QUOTED_SECRET_ASSIGNMENT,
            UNQUOTED_SECRET_ASSIGNMENT, URL_SECRET_PARAM, CREDENTIAL_SHAPED);

    private static final List<String> KEY_LITERALS = buildSecretKeyLiterals();
    private static final List<String> SHAPED_PREFIXES = List.of(
            "sk-", "sk_", "ak_", "pk_", "rk_", "ghp_", "xoxa_", "xoxb_", "xoxp_", "xoxr_", "xoxs_",
            "ya29_", "github_pat_", "akia", "aiza");
    private static final List<String> URL_SECRET_NAMES = List.of(
            "api_key", "api-key", "apikey", "secret", "password", "access_token", "accesstoken", "token", "key");

    private CredentialRedactor() {
    }

    /**
     * 按与网关一致的规则清洗凭证。保留首尾空白，不做 trim。
     */
    public static String scrub(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String out = BEARER_VALUE.matcher(text).replaceAll("$1" + REDACTION_TEXT);
        out = BASIC_VALUE.matcher(out).replaceAll("$1" + REDACTION_TEXT);
        out = SENSITIVE_HEADER_VALUE.matcher(out).replaceAll("$1" + REDACTION_TEXT);
        out = DOUBLE_QUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTION_TEXT + "\"");
        out = SINGLE_QUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTION_TEXT + "'");
        out = UNQUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTION_TEXT);
        out = URL_SECRET_PARAM.matcher(out).replaceAll("$1" + REDACTION_TEXT);
        return CREDENTIAL_SHAPED.matcher(out).replaceAll(REDACTION_TEXT);
    }

    /**
     * 流结束时的收尾脱敏：在常规规则之外，把尚未闭合的引号赋值也整体替换掉。
     * 仅用于最后冲刷剩余缓冲，正常的分帧发送仍使用 {@link #safePrefixLength(String)}。
     */
    public static String scrubFinal(String text) {
        String out = scrub(text);
        if (out == null || out.isBlank()) {
            return out;
        }
        out = UNCLOSED_DOUBLE_QUOTED_ASSIGNMENT.matcher(out)
                .replaceAll("$1" + REDACTION_TEXT);
        out = UNCLOSED_SINGLE_QUOTED_ASSIGNMENT.matcher(out)
                .replaceAll("$1" + REDACTION_TEXT);
        out = SHAPED_PARTIAL.matcher(out).replaceAll(REDACTION_TEXT);
        return out;
    }

    /**
     * 计算当前缓冲里可以立刻脱敏发送的安全前缀长度。
     *
     * <p>结尾仍可能被后续字符拼成凭证的部分（已经匹配到末尾的凭证规则、不完整的引号赋值、
     * Bearer/Basic 或密钥字段名的不完整前缀、常见密钥形状前缀、网址查询参数的不完整开头）
     * 会从该位置起留在缓冲里。返回 0 表示整段都还要等下一块文字。</p>
     */
    public static int safePrefixLength(String pending) {
        if (pending == null || pending.isEmpty()) {
            return 0;
        }
        int length = pending.length();
        int holdFrom = length;
        holdFrom = Math.min(holdFrom, matchEndingAtTail(BEARER_VALUE, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(BASIC_VALUE, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(SENSITIVE_HEADER_VALUE, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(DOUBLE_QUOTED_SECRET_ASSIGNMENT, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(SINGLE_QUOTED_SECRET_ASSIGNMENT, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(UNQUOTED_SECRET_ASSIGNMENT, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(URL_SECRET_PARAM, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(CREDENTIAL_SHAPED, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(UNCLOSED_DOUBLE_QUOTED_ASSIGNMENT, pending));
        holdFrom = Math.min(holdFrom, matchEndingAtTail(UNCLOSED_SINGLE_QUOTED_ASSIGNMENT, pending));
        holdFrom = Math.min(holdFrom, bearerBasicPartialStart(pending));
        holdFrom = Math.min(holdFrom, keyLiteralPartialStart(pending));
        holdFrom = Math.min(holdFrom, shapedPartialStart(pending));
        holdFrom = Math.min(holdFrom, urlPartialStart(pending));
        int cut = Math.max(0, Math.min(length, holdFrom));
        return moveCutOutsideCompleteMatches(pending, cut);
    }

    /**
     * 把切点移出任何一条已经完整匹配的凭证。
     *
     * <p>前面几条「可能还没写完」的规则给出的切点，有时会落在一条完整凭证内部（例如凭证后面紧跟
     * 空白时，某个结尾字母恰好是密钥字段名的开头）。直接按这个切点发送会把凭证拆成两半，
     * 前半段被整段替换成占位符，后半段则因为凑不成完整匹配而原样泄漏。这里把切点退到包含它的
     * 匹配起点，让整串凭证留在缓冲里，下一次冲刷时整段脱敏。</p>
     */
    private static int moveCutOutsideCompleteMatches(String text, int cut) {
        int adjusted = cut;
        boolean moved = true;
        while (moved && adjusted > 0) {
            moved = false;
            for (Pattern pattern : COMPLETE_MATCH_PATTERNS) {
                Matcher matcher = pattern.matcher(text);
                while (matcher.find()) {
                    if (matcher.start() >= adjusted) {
                        break;
                    }
                    if (adjusted < matcher.end()) {
                        adjusted = matcher.start();
                        moved = true;
                        break;
                    }
                }
                if (moved) {
                    break;
                }
            }
        }
        return adjusted;
    }

    private static int matchEndingAtTail(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        int result = text.length();
        while (matcher.find()) {
            if (matcher.end() == text.length()) {
                result = matcher.start();
            }
        }
        return result;
    }

    private static int bearerBasicPartialStart(String text) {
        Matcher matcher = BEARER_BASIC_PARTIAL.matcher(text);
        if (matcher.find()) {
            return matcher.start();
        }
        return text.length();
    }

    private static int keyLiteralPartialStart(String text) {
        int length = text.length();
        int from = Math.max(0, length - 40);
        int hold = length;
        for (int start = from; start < length; start++) {
            String tail = text.substring(start);
            char openingQuote = tail.charAt(0);
            boolean startsWithQuote = openingQuote == '"' || openingQuote == '\'';
            String core = startsWithQuote ? tail.substring(1) : tail;
            core = stripTrailingWhitespace(core);
            if (startsWithQuote && core.endsWith(String.valueOf(openingQuote))) {
                core = core.substring(0, core.length() - 1);
                core = stripTrailingWhitespace(core);
            }
            if (core.isEmpty()) {
                continue;
            }
            String lower = core.toLowerCase(Locale.ROOT);
            for (String literal : KEY_LITERALS) {
                if (literal.startsWith(lower) || literal.equals(lower)) {
                    return start;
                }
            }
        }
        return hold;
    }

    private static int shapedPartialStart(String text) {
        Matcher matcher = SHAPED_PARTIAL.matcher(text);
        if (matcher.find()) {
            return matcher.start();
        }
        int length = text.length();
        int from = Math.max(0, length - 16);
        for (int start = from; start < length; start++) {
            String tail = text.substring(start).toLowerCase(Locale.ROOT);
            if (tail.isBlank()) {
                continue;
            }
            for (String prefix : SHAPED_PREFIXES) {
                if (prefix.startsWith(tail)) {
                    return start;
                }
            }
        }
        return length;
    }

    private static int urlPartialStart(String text) {
        int length = text.length();
        int from = Math.max(0, length - 64);
        int marker = -1;
        for (int index = length - 1; index >= from; index--) {
            char ch = text.charAt(index);
            if (ch == '?' || ch == '&') {
                marker = index;
                break;
            }
            if (Character.isWhitespace(ch) || ch == '#' || ch == ')' || ch == ']' || ch == '}') {
                return length;
            }
        }
        if (marker < 0) {
            return length;
        }
        String tail = text.substring(marker + 1);
        if (tail.isEmpty()) {
            return marker;
        }
        int equals = tail.indexOf('=');
        if (equals < 0) {
            String lower = tail.toLowerCase(Locale.ROOT);
            return looksLikeUrlSecretNamePrefix(lower) ? marker : length;
        }
        String name = tail.substring(0, equals).toLowerCase(Locale.ROOT);
        String value = tail.substring(equals + 1);
        if (value.isEmpty()) {
            return looksLikeUrlSecretName(name) ? marker : length;
        }
        // 有值且还没有结束符时，若名字命中凭证参数规则，它在整段规则里已经匹配到末尾，
        // 上面 matchEndingAtTail 已经会把开头留住；这里只需处理名字可能是凭证参数的情况。
        return looksLikeUrlSecretName(name) ? marker : length;
    }

    private static boolean looksLikeUrlSecretName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (String word : URL_SECRET_NAMES) {
            if (name.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeUrlSecretNamePrefix(String tail) {
        for (String word : URL_SECRET_NAMES) {
            if (word.startsWith(tail) || tail.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static String stripTrailingWhitespace(String text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    private static List<String> buildSecretKeyLiterals() {
        List<String> literals = new ArrayList<>();
        for (String template : List.of(
                "api[_-]?key", "x[_-]?api[_-]?key", "openai[_-]?api[_-]?key", "access[_-]?key",
                "secret", "client[_-]?secret", "password", "passwd", "credential", "credentials",
                "authorization", "proxy[_-]?authorization", "token", "access[_-]?token",
                "refresh[_-]?token", "auth[_-]?token", "x[_-]?auth[_-]?token", "bearer[_-]?token",
                "id[_-]?token", "session[_-]?token", "private[_-]?key", "csrf[_-]?token",
                "cookie", "set[_-]?cookie")) {
            literals.addAll(expandOptionalSeparators(template));
        }
        return List.copyOf(literals);
    }

    private static List<String> expandOptionalSeparators(String template) {
        List<String> results = List.of("");
        int index = 0;
        while (index < template.length()) {
            int marker = template.indexOf("[_-]?", index);
            if (marker < 0) {
                String suffix = template.substring(index).toLowerCase(Locale.ROOT);
                results = results.stream().map(prefix -> prefix + suffix).toList();
                break;
            }
            String literal = template.substring(index, marker).toLowerCase(Locale.ROOT);
            results = results.stream().map(prefix -> prefix + literal).toList();
            List<String> expanded = new ArrayList<>();
            for (String prefix : results) {
                expanded.add(prefix + "_");
                expanded.add(prefix + "-");
                expanded.add(prefix);
            }
            results = expanded;
            index = marker + 4;
        }
        return results;
    }
}
