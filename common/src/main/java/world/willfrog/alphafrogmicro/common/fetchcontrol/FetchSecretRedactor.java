package world.willfrog.alphafrogmicro.common.fetchcontrol;

import java.util.regex.Pattern;

/**
 * 抓取任务文本里的凭据脱敏规则（执行侧 {@code FetchRedaction} 与控制面
 * {@code FetchTextSanitizer} 共用同一套规则，避免两边因为正则写法不一致漏脱敏）。
 *
 * <p>覆盖两类写法：</p>
 * <ul>
 *   <li>键值形式（JSON 引号键值、URL 查询串、普通 {@code key=value} 或 {@code key: value}）：
 *       常见敏感键名包括 token、access_token、refresh_token、api_key、api-key、apikey、
 *       access_key、access-key、secret、secret_key、client_secret、password、passwd、
 *       authorization、x-api-key；键名不区分大小写，也兼容驼峰形式（例如 apiKey）。</li>
 *   <li>HTTP 头形式：{@code Authorization: Bearer <凭据>}、{@code Authorization: Token <凭据>}
 *       （以及 Basic / Digest）会把方案词和凭据整段替换成 {@code ***}，不会只替换
 *       Bearer 或 Token 单词而把后面的令牌留在文本里。</li>
 * </ul>
 *
 * <p>只匹配“键名后面紧跟 = 或 : 再跟值”的片段；普通说明文字（例如 “token refresh failed”、
 * “password policy”）不会被误替换。</p>
 */
public final class FetchSecretRedactor {

    /** 替换后的统一掩码。 */
    public static final String MASK = "***";

    /**
     * 敏感键名集合。顺序上把更长的组合键放在前面，例如 access_token 要排在 token 之前，
     * secret_key 要排在 secret 之前；同时兼容下划线、连字符、无分隔符（apikey）。
     */
    private static final String SENSITIVE_KEYS =
            "authorization|x[_-]?api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|"
                    + "api[_-]?key|apikey|access[_-]?key|secret[_-]?key|client[_-]?secret|"
                    + "secret|password|passwd|token";

    /**
     * 键名前缀：允许行首或任意非字母数字字符（空格、引号、问号、&amp;、括号、冒号等）
     * 作为边界；键名后面允许有一个收尾引号（JSON 键），再接等号或冒号与空白。
     * 捕获组 1 会原样保留在替换结果里。
     */
    private static final String KEY_PREFIX =
            "(?i)((?:^|[^A-Za-z0-9])(?:" + SENSITIVE_KEYS + ")(?:[\"'])?\\s*[:=]\\s*)";

    /** 键值后是双引号包裹的值（JSON 字符串、双引号参数），支持转义引号。 */
    private static final Pattern DOUBLE_QUOTED_VALUE =
            Pattern.compile(KEY_PREFIX + "\"((?:[^\"\\\\]|\\\\.)*)\"");

    /** 键值后是单引号包裹的值，支持转义引号。 */
    private static final Pattern SINGLE_QUOTED_VALUE =
            Pattern.compile(KEY_PREFIX + "'((?:[^'\\\\]|\\\\.)*)'");

    /**
     * 键值后是不带引号的值。如果值前面是 HTTP 认证方案词（Bearer / Token / Basic / Digest），
     * 会把方案词与后面的凭据一起匹配掉，替换后保留键名、等号/冒号，整段值变成 ***。
     */
    private static final Pattern UNQUOTED_VALUE =
            Pattern.compile(KEY_PREFIX + "(?:(?:bearer|token|basic|digest)\\s+)?[^\\s,&;}\\)\"']+");

    private FetchSecretRedactor() {
    }

    /**
     * 把文本里的敏感凭据值替换为 {@code ***}。null 或空串原样返回。
     * 重复调用结果保持稳定（已经替换成 {@code ***} 的值再次脱敏仍是 {@code ***}）。
     */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = DOUBLE_QUOTED_VALUE.matcher(text).replaceAll("$1\"" + MASK + "\"");
        result = SINGLE_QUOTED_VALUE.matcher(result).replaceAll("$1'" + MASK + "'");
        result = UNQUOTED_VALUE.matcher(result).replaceAll("$1" + MASK);
        return result;
    }
}
