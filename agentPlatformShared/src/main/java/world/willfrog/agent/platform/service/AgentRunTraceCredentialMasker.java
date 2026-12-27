package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 运行轨迹长期留存统一凭据替换器。
 *
 * <p>本类在长期明细写入服务准备负载时调用，把六类长期留存内容里的凭据统一替换为固定占位符
 * {@code [REDACTED]}：</p>
 * <ul>
 *   <li>提示词（PROMPT）、工具参数（TOOL_PARAMS）：按 JSON 结构递归处理，键名归一化（转小写并去掉非字母数字字符）
 *       后命中敏感键名或其敏感后缀时，把整个字段值替换为占位符；数组与嵌套对象同样递归处理；模型用量计数字段
 *       （如 prompt_tokens、completion_tokens、total_tokens、input_tokens、output_tokens、cached_tokens、
 *       reasoning_tokens 等）保持原样，不当作令牌误遮。</li>
 *   <li>原始请求响应（RAW_HTTP）：按 JSON 结构递归处理；请求/响应头按请求头名称整值替换；请求 URL 的查询参数按敏感键名
 *       替换参数值并保留 URL 其余部分；请求体、响应体若为 JSON 容器则递归脱敏，否则按自由文本规则处理。</li>
 *   <li>思维链（REASONING）、模型输出（MODEL_OUTPUT）、工具输出（TOOL_OUTPUT），以及无法解析为 JSON 的请求/响应体
 *       和工具参数：按自由文本规则处理，覆盖 Bearer/Basic 认证值、敏感请求头整行、key=value 与 key: value
 *       （含单双引号与未闭合形态）、URL 查询参数里的密钥、常见密钥形态前缀（sk-、sk_、ak_、pk_、rk_、ghp_、
 *       xox[baprs]_、ya29_、AKIA、AIza、github_pat_ 等）以及 JWT（三段 base64url、以 eyJ 开头）。</li>
 *   <li>已知密钥值：调用方每次传入当前生效的密钥值集合（例如平台模型服务方配置里的 api-key 值）；非空、非空白且
 *       长度不少于 8 个字符的值在任意内容中出现时整体替换为占位符，即使不含常见密钥前缀。本类不保存密钥值，
 *       无状态，支持热快照刷新后传入新值集合；内部不做任何日志输出，避免打印密钥值。</li>
 * </ul>
 *
 * <p>不脱敏范围：个人身份信息（姓名、证件、联系方式等）与持仓、交易数据原样保留；模型输出正文、业务表格、SQL、代码
 * 本身不因“看起来像数据”被整段替换。已经是 {@code [REDACTED]} 的值保持不变，重复调用结果一致（幂等）。</p>
 *
 * <p>与现有工具的区别：</p>
 * <ul>
 *   <li>不复用 {@link RawHttpLogger} 的脱敏输出：它只覆盖少数请求头与请求 JSON 顶层字符串字段，采用保留前后片段的
 *       部分掩码，响应体、URL 查询参数、password/secret/cookie 等字段不覆盖，解析失败时回退为未脱敏文本；而且它面向
 *       调试/观测记录，不是长期明文落库前的统一入口。</li>
 *   <li>参考 {@code world.willfrog.agent.platform.display.CredentialRedactor} 的文本正则规则，但占位符统一为
 *       {@code [REDACTED]}，并补充 JWT 形态、未闭合赋值与 URL 查询参数按敏感键名判断的规则；本类还额外处理
 *       结构化 JSON 的字段级替换与已知密钥值整段替换，且对解析失败文本降级为文本规则，不会跳过脱敏。</li>
 * </ul>
 *
 * <p>异常约定：任何情况下都不向调用方抛出异常。若脱敏过程中出现未预期异常（例如调用方传入的密钥集合遍历失败），
 * 返回保守结果 {@code [REDACTED]} 并通过 {@link MaskResult#failed()} 告知调用方计失败，绝不返回原始明文。</p>
 */
public final class AgentRunTraceCredentialMasker {

    /** 统一占位符。 */
    public static final String REDACTED = "[REDACTED]";

    /** 六类长期留存内容类型英文短码，与数据库 content_type 取值一致。 */
    public static final String CONTENT_TYPE_PROMPT = "PROMPT";
    public static final String CONTENT_TYPE_REASONING = "REASONING";
    public static final String CONTENT_TYPE_MODEL_OUTPUT = "MODEL_OUTPUT";
    public static final String CONTENT_TYPE_TOOL_PARAMS = "TOOL_PARAMS";
    public static final String CONTENT_TYPE_TOOL_OUTPUT = "TOOL_OUTPUT";
    public static final String CONTENT_TYPE_RAW_HTTP = "RAW_HTTP";

    /** 归档事件正文：走自由文本规则，不解析或重新序列化 JSON。 */
    public static final String CONTENT_TYPE_EVENT = "EVENT";

    /** 已知密钥值参与整段替换的最短长度，过短的值容易误伤普通文本。 */
    private static final int MIN_KNOWN_SECRET_LENGTH = 8;

    /** 严格 JSON 解析器：保留大数精度，拒绝尾部多余内容，避免把非完整 JSON 当成结构化内容。 */
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** RAW_HTTP 结构里需要按“内嵌 JSON 文本”再做一次结构化解析的字段（归一化后）。 */
    private static final Set<String> RAW_HTTP_BODY_KEYS = Set.of("body", "requestbody", "responsebody");

    /** 结构化 JSON 中明确按单元格/整名判断的敏感键（均已归一化）。 */
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "authorization", "proxyauthorization",
            "cookie", "setcookie",
            "apikey", "xapikey", "openaiapikey", "xgoogapikey",
            "accesskey", "accesskeyid",
            "secret", "secretkey", "clientsecret", "clientsecretkey",
            "password", "passwd",
            "credential", "credentials",
            "privatekey",
            "accesstoken", "refreshtoken", "authtoken", "xauthtoken",
            "bearertoken", "idtoken", "sessiontoken", "csrftoken",
            "securitytoken", "apitoken", "xapitoken", "oauthtoken", "webtoken",
            "token", "xtoken",
            "signingkey", "encryptionkey", "masterkey"
    );

    /** 结构化 JSON 中按敏感后缀匹配的键名后缀（均已归一化）。 */
    private static final List<String> SENSITIVE_KEY_SUFFIXES = List.of(
            "apikey", "apikeys", "accesskey", "accesskeys", "accesskeyid", "accesskeyids",
            "secretkey", "secretkeys", "secret", "secrets", "clientsecrets",
            "password", "passwd", "credential", "credentials",
            "authorization", "cookie", "cookies", "setcookies", "privatekey", "privatekeys",
            "accesstoken", "refreshtoken", "authtoken", "bearertoken",
            "idtoken", "sessiontoken", "csrftoken",
            "securitytoken", "apitoken", "oauthtoken", "webtoken", "xtoken",
            "signingkey", "signingkeys", "encryptionkey", "encryptionkeys",
            "masterkey", "masterkeys", "appkey", "appkeys", "clientkey", "clientkeys",
            "authkey", "authkeys",
            "token", "tokens"
    );

    /**
     * 明确属于访问令牌的复数键名（归一化后）；这些键名虽然以 tokens 结尾，但不是模型用量计量字段，
     * 需要参与敏感后缀匹配。
     */
    private static final List<String> CREDENTIAL_PLURAL_TOKEN_SUFFIXES = List.of(
            "accesstokens", "refreshtokens", "authtokens", "bearertokens",
            "idtokens", "sessiontokens", "csrftokens", "securitytokens",
            "oauthtokens", "webtokens"
    );

    /**
     * 模型用量计量字段（归一化后）。这些字段表示词元数量而不是访问令牌，必须原样保留；
     * 结构化键判断时优先于敏感后缀匹配。
     */
    private static final Set<String> USAGE_COUNTER_KEYS = Set.of(
            "prompttokens", "completiontokens", "totaltokens", "inputtokens", "outputtokens",
            "cachedtokens", "reasoningtokens", "thinkingtokens", "audiotokens", "imagetokens",
            "prompttoken", "completiontoken", "totaltoken", "inputtoken", "outputtoken",
            "cachedtoken", "reasoningtoken", "thinkingtoken",
            "maxtokens", "maxtoken", "maxcompletiontokens", "maxcompletiontoken",
            "maxoutputtokens", "maxoutputtoken", "maxinputtokens", "maxinputtoken",
            "maxprompttokens", "maxprompttoken",
            "tokenusage", "tokencount", "tokensused", "usage", "totalusage"
    );

    /** URL 查询参数中明确按全名判断的敏感键（归一化后）。 */
    private static final Set<String> SENSITIVE_URL_PARAM_NAMES = Set.of(
            "key", "apikey", "xapikey", "openaiapikey", "xgoogapikey",
            "token", "xtoken", "accesstoken", "refreshtoken", "authtoken", "xauthtoken",
            "idtoken", "sessiontoken", "csrftoken", "bearertoken",
            "secret", "clientsecret", "secretkey", "password", "passwd",
            "accesskey", "accesskeyid", "privatekey", "credential", "credentials",
            "authorization", "proxyauthorization", "cookie", "setcookie",
            "sig", "signature", "auth", "securitytoken", "apitoken", "oauthtoken",
            "appkey", "clientkey"
    );

    /** URL 查询参数中按敏感后缀匹配的键名后缀（归一化后；刻意不包含裸 key 后缀，避免误伤 monkey 等普通单词）。 */
    private static final List<String> SENSITIVE_URL_PARAM_SUFFIXES = List.of(
            "apikey", "accesskey", "accesskeyid", "secretkey", "secret",
            "password", "passwd", "credential", "credentials",
            "authorization", "cookie", "privatekey",
            "token", "signingkey", "authkey", "masterkey", "appkey", "clientkey",
            "securitytoken", "signature"
    );

    /** 自由文本规则中的敏感字段名（沿用 CredentialRedactor 规则集，补充 cookie/set-cookie、secret_key、安全令牌等）。 */
    private static final String SECRET_KEY_PATTERN =
            "(?:api[_-]?key|x[_-]?api[_-]?key|openai[_-]?api[_-]?key|x[_-]?goog[_-]?api[_-]?key"
                    + "|access[_-]?key[_-]?id|access[_-]?key|secret[_-]?key|client[_-]?secret|secret"
                    + "|password|passwd|credential|credentials|proxy[_-]?authorization|authorization"
                    + "|set[_-]?cookie|cookie"
                    + "|access[_-]?token|refresh[_-]?token|auth[_-]?token|x[_-]?auth[_-]?token"
                    + "|bearer[_-]?token|id[_-]?token|session[_-]?token|csrf[_-]?token"
                    + "|security[_-]?token|private[_-]?key|token)";

    private static final Pattern BEARER_VALUE = Pattern.compile(
            "(?i)(bearer\\s+)[A-Za-z0-9._\\-+/=]+");
    private static final Pattern BASIC_VALUE = Pattern.compile(
            "(?i)(basic\\s+)[A-Za-z0-9._\\-+/=]+");
    private static final Pattern SENSITIVE_HEADER_VALUE = Pattern.compile(
            "(?i)(\\b(?:proxy-authorization|authorization|set-cookie|cookie|x-api-key|api-key"
                    + "|x-auth-token|x-api-token|api-token|x-goog-api-key|openai-api-key"
                    + "|x-openai-api-key)[ \\t]*+:[ \\t]*+)[^\\r\\n]*");
    // 引号值统一写成「非引号/非反斜杠片段 + 若干转义片段」的线性写法，
    // 不用 `(?:转义|单个字符)*` 循环分组，避免长值（数万字符以上）按字符递归导致 StackOverflowError。
    private static final Pattern DOUBLE_QUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?[ \\t]*+[:=][ \\t]*+\")"
                    + "([^\"\\\\\\r\\n]*(?:\\\\.[^\"\\\\\\r\\n]*)*)\"");
    private static final Pattern SINGLE_QUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?[ \\t]*+[:=][ \\t]*+')"
                    + "([^'\\\\\\r\\n]*(?:\\\\.[^'\\\\\\r\\n]*)*)'");
    /**
     * 未加引号的赋值；遇到已经是 [REDACTED] 的值直接跳过，保证幂等且不吞掉后面的 URL 片段等分隔内容。
     * 取值在下一个敏感字段赋值、分隔符或行尾之前停止，避免同一行里的后续字段名被一并吞掉。
     */
    private static final Pattern UNQUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?" + SECRET_KEY_PATTERN + "[\"']?[ \\t]*+[:=][ \\t]*+)(?![\"'])(?!\\[REDACTED\\])"
                    + "([^&;,\\r\\n]+?)"
                    + "(?=[ \\t]+[\"']?" + SECRET_KEY_PATTERN + "[\"']?[ \\t]*+[:=]|[&;,\\r\\n]|$)");
    /** URL 查询参数：支持未加引号、双引号/单引号成对、以及未闭合引号三种取值形态。 */
    private static final Pattern URL_QUERY_PARAM = Pattern.compile(
            "([?&])([^=&#\\s\"'<>()\\[\\]{}]+)="
                    + "(?:\"([^\"]*)\"|'([^']*)'|\"([^\"&#\\s]*)(?=[&#\\s]|$)|'([^'&#\\s]*)(?=[&#\\s]|$)|([^&#\\s\"'<>(){}]*))");
    private static final Pattern CREDENTIAL_SHAPED = Pattern.compile(
            "(?i)\\b(?:sk|ak|pk|rk|ghp|gho|ghu|ghs|ghr|xox[baprs]|ya29)_[A-Za-z0-9._\\-]{12,}\\b"
                    + "|\\bsk-[A-Za-z0-9._\\-]{12,}\\b"
                    + "|\\bAKIA[0-9A-Z]{16}\\b"
                    + "|\\bAIza[0-9A-Za-z_\\-]{20,}\\b"
                    + "|\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"
                    + "|\\bglpat-[A-Za-z0-9_\\-]{20,}\\b");
    /** JWT：三段 base64url、以 eyJ 开头（对应 JSON 头部对象）。 */
    private static final Pattern JWT_VALUE = Pattern.compile(
            "(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*(?![A-Za-z0-9_-])");
    private static final Pattern UNCLOSED_DOUBLE_QUOTED_ASSIGNMENT = Pattern.compile(
            "(?im)([\"']?" + SECRET_KEY_PATTERN + "[\"']?[ \\t]*+[:=][ \\t]*+\")"
                    + "[^\"\\\\\\r\\n]*(?:\\\\.[^\"\\\\\\r\\n]*)*\\\\?$");
    private static final Pattern UNCLOSED_SINGLE_QUOTED_ASSIGNMENT = Pattern.compile(
            "(?im)([\"']?" + SECRET_KEY_PATTERN + "[\"']?[ \\t]*+[:=][ \\t]*+')"
                    + "[^'\\\\\\r\\n]*(?:\\\\.[^'\\\\\\r\\n]*)*\\\\?$");
    /** 文本结尾处尚未写完的常见密钥形状前缀，作为兜底替换。 */
    private static final Pattern SHAPED_PARTIAL = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(?:sk-|sk_|ak_|pk_|rk_|ghp_|gho_|ghu_|ghs_|ghr_|xox[baprs]_|ya29_"
                    + "|github_pat_|glpat-)[A-Za-z0-9._\\-]*$"
                    + "|(?<![A-Za-z0-9_])(?:akia|aiza)[A-Za-z0-9_\\-]*$");

    private AgentRunTraceCredentialMasker() {
    }

    /**
     * 脱敏结果。
     *
     * @param content 脱敏后的内容；为空内容时与输入一致（null 返回 null）。失败时固定为 {@code [REDACTED]}，
     *                绝不返回原始明文
     * @param failed  是否在脱敏过程中出现未预期异常；调用方可据此计失败指标并决定不写原文
     */
    public record MaskResult(String content, boolean failed) {
    }

    /**
     * 统一入口：按内容类型脱敏。
     *
     * @param contentType        六类内容类型英文短码（大小写不敏感）；为空或未知类型按自由文本规则处理
     * @param content            待脱敏内容，可传 null
     * @param knownSecretValues  调用方每次传入的当前已知密钥值集合（无状态，可传 null 或空集合）；
     *                           空值、空白值及长度少于 8 个字符的值会被跳过，调用方不应把该集合写入日志
     * @return 脱敏后的内容；输入为 null 时返回 null
     */
    public static String mask(String contentType, String content, Collection<String> knownSecretValues) {
        return maskWithResult(contentType, content, knownSecretValues).content();
    }

    /**
     * 统一入口（不传已知密钥值集合）。
     */
    public static String mask(String contentType, String content) {
        return maskWithResult(contentType, content, List.of()).content();
    }

    /**
     * 与 {@link #mask(String, String, Collection)} 相同的入口，同时返回是否发生脱敏失败。
     *
     * <p>本方法不会抛出异常：解析失败降级为文本规则；出现未预期异常时返回
     * {@code new MaskResult("[REDACTED]", true)}，避免原始明文继续向下传递。</p>
     */
    public static MaskResult maskWithResult(String contentType, String content,
                                            Collection<String> knownSecretValues) {
        if (content == null) {
            return new MaskResult(null, false);
        }
        try {
            List<String> secrets = prepareKnownSecretValues(knownSecretValues);
            MaskContext context = new MaskContext(secrets);
            String masked = dispatch(contentType, content, context);
            if (masked == null) {
                return new MaskResult(REDACTED, true);
            }
            if (!secrets.isEmpty()) {
                // 结构化/文本规则之外的兜底扫描：覆盖 JSON 键名、URL 片段等任何位置出现的已知密钥值。
                String swept = replaceKnownSecretValues(masked, secrets);
                if (!swept.equals(masked)) {
                    masked = swept;
                }
            }
            return new MaskResult(masked, false);
        } catch (Throwable t) {
            // 不向调用方抛出异常，也不在异常路径返回原文；不记录异常信息，避免意外泄露密钥值。
            return new MaskResult(REDACTED, true);
        }
    }

    /**
     * 只做“已知密钥值整段替换”：把集合中出现于文本各处的已知密钥值整体替换为 {@code [REDACTED]}。
     *
     * <p>空值、空白值、长度少于 8 个字符的值会被跳过；不打印任何密钥值；异常时保守返回 {@code [REDACTED]}。</p>
     */
    public static String maskKnownSecretValues(String text, Collection<String> knownSecretValues) {
        if (text == null) {
            return null;
        }
        try {
            return replaceKnownSecretValues(text, prepareKnownSecretValues(knownSecretValues));
        } catch (Throwable t) {
            return REDACTED;
        }
    }

    private static String dispatch(String contentType, String content, MaskContext context) {
        String normalizedType = contentType == null ? "" : contentType.trim().toUpperCase(Locale.ROOT);
        return switch (normalizedType) {
            case CONTENT_TYPE_PROMPT, CONTENT_TYPE_TOOL_PARAMS -> maskStructuredOrText(content, context);
            case CONTENT_TYPE_RAW_HTTP -> maskRawHttp(content, context);
            case CONTENT_TYPE_REASONING, CONTENT_TYPE_MODEL_OUTPUT, CONTENT_TYPE_TOOL_OUTPUT ->
                    maskStringValue(content, context);
            default -> maskStringValue(content, context);
        };
    }

    /** 结构化 JSON 内容：解析成功递归按键脱敏；不是 JSON 容器或解析失败时降级按自由文本规则处理。 */
    private static String maskStructuredOrText(String content, MaskContext context) {
        if (!looksLikeJsonContainer(content)) {
            return maskStringValue(content, context);
        }
        Object parsed;
        try {
            parsed = JSON.readValue(content, Object.class);
        } catch (Exception e) {
            // 解析失败不能跳过脱敏，按自由文本规则扫描原文。
            return maskStringValue(content, context);
        }
        if (!(parsed instanceof Map<?, ?>) && !(parsed instanceof List<?>)) {
            return maskStringValue(content, context);
        }
        MaskContext nested = new MaskContext(context.knownSecretValues);
        Object masked = maskJsonNode(parsed, false, nested);
        if (!nested.changed) {
            return content;
        }
        try {
            return JSON.writeValueAsString(masked);
        } catch (Exception e) {
            return REDACTED;
        }
    }

    /** 原始请求响应 JSON：结构递归；请求/响应体若为内嵌 JSON 文本再递归一层，否则按文本规则。 */
    private static String maskRawHttp(String content, MaskContext context) {
        if (!looksLikeJsonContainer(content)) {
            return maskStringValue(content, context);
        }
        Object parsed;
        try {
            parsed = JSON.readValue(content, Object.class);
        } catch (Exception e) {
            return maskStringValue(content, context);
        }
        if (!(parsed instanceof Map<?, ?>) && !(parsed instanceof List<?>)) {
            return maskStringValue(content, context);
        }
        MaskContext nested = new MaskContext(context.knownSecretValues);
        Object masked = maskJsonNode(parsed, true, nested);
        if (!nested.changed) {
            return content;
        }
        try {
            return JSON.writeValueAsString(masked);
        } catch (Exception e) {
            return REDACTED;
        }
    }

    /**
     * 递归处理 JSON 节点。
     *
     * @param rawHttpMode 仅 RAW_HTTP 顶层结构为 true，用于识别 request.body / response.body 这类内嵌 JSON 文本字段
     */
    private static Object maskJsonNode(Object value, boolean rawHttpMode, MaskContext context) {
        if (value instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? null : String.valueOf(entry.getKey());
                Object child = entry.getValue();
                String normalized = normalizeKey(key);
                if (!normalized.isEmpty() && isUsageCounterKey(normalized) && child instanceof Number) {
                    // 只有数值型用量计数叶子字段原样保留；容器（例如 usage 对象/数组）继续递归脱敏，
                    // 避免用量子树里的 api_key、token 等字符串凭据被整体跳过。
                    out.put(key, child);
                    continue;
                }
                if (isSensitiveKey(normalized)) {
                    if (child == null || REDACTED.equals(child)) {
                        out.put(key, child);
                    } else {
                        out.put(key, REDACTED);
                        context.changed = true;
                    }
                    continue;
                }
                if (rawHttpMode && RAW_HTTP_BODY_KEYS.contains(normalized) && child instanceof String bodyText) {
                    String maskedBody = maskRawHttpBody(bodyText, context);
                    if (!maskedBody.equals(bodyText)) {
                        context.changed = true;
                    }
                    out.put(key, maskedBody);
                    continue;
                }
                boolean childRawHttpMode = rawHttpMode
                        && !"headers".equals(normalized)
                        && !RAW_HTTP_BODY_KEYS.contains(normalized);
                Object maskedChild = maskJsonNode(child, childRawHttpMode, context);
                out.put(key, maskedChild);
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(maskJsonNode(item, rawHttpMode, context));
            }
            return out;
        }
        if (value instanceof String stringValue) {
            String masked = maskStringValue(stringValue, context);
            if (!masked.equals(stringValue)) {
                context.changed = true;
            }
            return masked;
        }
        return value;
    }

    /** RAW_HTTP 的 body 字段：若为 JSON 容器则结构化脱敏，否则（或解析失败）按自由文本规则。 */
    private static String maskRawHttpBody(String body, MaskContext context) {
        if (body == null || body.isEmpty()) {
            return body;
        }
        if (looksLikeJsonContainer(body)) {
            Object parsed;
            try {
                parsed = JSON.readValue(body, Object.class);
            } catch (Exception e) {
                return maskStringValue(body, context);
            }
            if (parsed instanceof Map<?, ?> || parsed instanceof List<?>) {
                MaskContext nested = new MaskContext(context.knownSecretValues);
                Object masked = maskJsonNode(parsed, false, nested);
                if (!nested.changed) {
                    return body;
                }
                try {
                    return JSON.writeValueAsString(masked);
                } catch (Exception e) {
                    return REDACTED;
                }
            }
        }
        return maskStringValue(body, context);
    }

    /** 先替换已知密钥值，再按自由文本规则脱敏。 */
    private static String maskStringValue(String text, MaskContext context) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = replaceKnownSecretValues(text, context.knownSecretValues);
        return applyFreeTextRules(out);
    }

    /** 自由文本规则：只替换凭据值，不删除字段名；替换结果保持幂等。 */
    private static String applyFreeTextRules(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        // URL 查询参数先处理，再执行字段赋值规则；后者通过负向前瞻跳过已是 [REDACTED] 的值，避免吞掉 #fragment 等 URL 其余部分。
        String out = maskUrlQueryParameters(text);
        out = BEARER_VALUE.matcher(out).replaceAll("$1" + REDACTED);
        out = BASIC_VALUE.matcher(out).replaceAll("$1" + REDACTED);
        out = SENSITIVE_HEADER_VALUE.matcher(out).replaceAll("$1" + REDACTED);
        out = JWT_VALUE.matcher(out).replaceAll(Matcher.quoteReplacement(REDACTED));
        out = DOUBLE_QUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTED + "\"");
        out = SINGLE_QUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTED + "'");
        out = UNQUOTED_SECRET_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTED);
        out = CREDENTIAL_SHAPED.matcher(out).replaceAll(Matcher.quoteReplacement(REDACTED));
        out = UNCLOSED_DOUBLE_QUOTED_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTED);
        out = UNCLOSED_SINGLE_QUOTED_ASSIGNMENT.matcher(out).replaceAll("$1" + REDACTED);
        out = SHAPED_PARTIAL.matcher(out).replaceAll(Matcher.quoteReplacement(REDACTED));
        return out;
    }

    /** 只替换 URL 查询参数里敏感键名对应的值，保留协议、主机、路径、其他参数与 #fragment。 */
    private static String maskUrlQueryParameters(String text) {
        if (text == null || text.isEmpty() || text.indexOf('=') < 0) {
            return text;
        }
        Matcher matcher = URL_QUERY_PARAM.matcher(text);
        StringBuilder builder = new StringBuilder(text.length());
        boolean changed = false;
        while (matcher.find()) {
            String replacement = matcher.group(0);
            String name = matcher.group(2);
            if (isSensitiveUrlParamName(name)) {
                String delimiter = matcher.group(1);
                String maskedValue;
                if (matcher.group(3) != null) {
                    maskedValue = "\"" + REDACTED + "\"";
                } else if (matcher.group(4) != null) {
                    maskedValue = "'" + REDACTED + "'";
                } else if (matcher.group(5) != null) {
                    maskedValue = "\"" + REDACTED;
                } else if (matcher.group(6) != null) {
                    maskedValue = "'" + REDACTED;
                } else {
                    maskedValue = REDACTED;
                }
                String candidate = delimiter + name + "=" + maskedValue;
                if (!candidate.equals(matcher.group(0))) {
                    changed = true;
                    replacement = candidate;
                }
            }
            matcher.appendReplacement(builder, Matcher.quoteReplacement(replacement));
        }
        if (!changed) {
            return text;
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    /** 判断 URL 查询参数名是否敏感：按归一化键名与敏感后缀匹配，排除用量计数键。 */
    private static boolean isSensitiveUrlParamName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return false;
        }
        String decoded = percentDecode(rawName);
        String normalized = normalizeKey(decoded);
        if (normalized.isEmpty() || isUsageCounterKey(normalized)) {
            return false;
        }
        if (SENSITIVE_URL_PARAM_NAMES.contains(normalized)) {
            return true;
        }
        for (String suffix : SENSITIVE_URL_PARAM_SUFFIXES) {
            if (normalized.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSensitiveKey(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return false;
        }
        if (isUsageCounterKey(normalized)) {
            return false;
        }
        if (SENSITIVE_KEYS.contains(normalized)) {
            return true;
        }
        for (String suffix : SENSITIVE_KEY_SUFFIXES) {
            if (normalized.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /** 判断归一化键名是否属于模型用量计量字段。 */
    private static boolean isUsageCounterKey(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return false;
        }
        for (String suffix : CREDENTIAL_PLURAL_TOKEN_SUFFIXES) {
            if (normalized.endsWith(suffix)) {
                return false;
            }
        }
        if (USAGE_COUNTER_KEYS.contains(normalized)) {
            return true;
        }
        return normalized.endsWith("tokens")
                || normalized.endsWith("tokencount")
                || normalized.endsWith("tokenusage")
                || normalized.endsWith("tokensused")
                || normalized.endsWith("tokenlimit")
                || normalized.endsWith("tokenslimit")
                || normalized.endsWith("tokenmax")
                || normalized.endsWith("tokensmax")
                || normalized.endsWith("tokentotal")
                || normalized.endsWith("tokenbudget");
    }

    /** 键名归一化：转小写并去掉所有非字母数字字符，例如 X-Api-Key 与 apiKey 都得到 xapikey / apikey。 */
    private static String normalizeKey(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        String lower = key.toLowerCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) {
                builder.append(ch);
            }
        }
        return builder.toString();
    }

    private static boolean looksLikeJsonContainer(String content) {
        if (content == null) {
            return false;
        }
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (ch == '\uFEFF') {
                continue;
            }
            if (!Character.isWhitespace(ch)) {
                return ch == '{' || ch == '[';
            }
        }
        return false;
    }

    private static String percentDecode(String value) {
        if (value.indexOf('%') < 0 && value.indexOf('+') < 0) {
            return value;
        }
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return value;
        }
    }

    /**
     * 过滤并规范化调用方传入的已知密钥值：跳过空值、空白值、过短值以及会破坏占位符的值，
     * 去重后按长度从长到短排序，避免较短密钥先替换导致较长密钥尾部残留。
     */
    private static List<String> prepareKnownSecretValues(Collection<String> rawValues) {
        if (rawValues == null || rawValues.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : rawValues) {
            if (value == null || value.isBlank() || value.strip().length() < MIN_KNOWN_SECRET_LENGTH) {
                continue;
            }
            if (REDACTED.contains(value)) {
                // 防止把 [REDACTED] 本身拆开替换，保证幂等。
                continue;
            }
            unique.add(value);
        }
        if (unique.isEmpty()) {
            return List.of();
        }
        List<String> values = new ArrayList<>(unique);
        values.sort((left, right) -> {
            int lengthCompare = Integer.compare(right.length(), left.length());
            return lengthCompare != 0 ? lengthCompare : left.compareTo(right);
        });
        return List.copyOf(values);
    }

    private static String replaceKnownSecretValues(String text, List<String> secrets) {
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return text;
        }
        String out = text;
        for (String secret : secrets) {
            if (out.contains(secret)) {
                out = out.replace(secret, REDACTED);
            }
        }
        return out;
    }

    private static final class MaskContext {
        private final List<String> knownSecretValues;
        private boolean changed;

        private MaskContext(List<String> knownSecretValues) {
            this.knownSecretValues = knownSecretValues;
        }
    }
}
