package world.willfrog.alphafrogmicro.common.tiingo;

/**
 * 多市场代码规范化：写入数据库和对外返回的代码统一为大写带后缀形式。
 * 股份类别点号改连字符，避免与市场后缀分隔符冲突。
 */
public final class TiingoTsCodeNormalizer {

    public static final String SUFFIX_US = ".US";
    public static final String SUFFIX_FX = ".FX";
    public static final String SUFFIX_CRYPTO = ".CRYPTO";

    private TiingoTsCodeNormalizer() {
    }

    public static String normalizeUsEquity(String raw) {
        String trimmed = trimToEmpty(raw).toUpperCase();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.endsWith(SUFFIX_US)) {
            trimmed = trimmed.substring(0, trimmed.length() - SUFFIX_US.length());
        }
        trimmed = shareClassDotToHyphen(trimmed);
        return trimmed + SUFFIX_US;
    }

    public static String toTiingoUsTicker(String tsCode) {
        String normalized = normalizeUsEquity(tsCode);
        if (normalized.endsWith(SUFFIX_US)) {
            return normalized.substring(0, normalized.length() - SUFFIX_US.length());
        }
        return normalized;
    }

    public static String normalizeFx(String raw) {
        String pair = stripSuffix(trimToEmpty(raw).toUpperCase(), SUFFIX_FX);
        if (pair.isEmpty()) {
            return "";
        }
        return pair + SUFFIX_FX;
    }

    public static String toTiingoFxTicker(String tsCode) {
        return stripSuffix(normalizeFx(tsCode), SUFFIX_FX).toLowerCase();
    }

    public static String normalizeCrypto(String raw) {
        String pair = stripSuffix(trimToEmpty(raw).toUpperCase(), SUFFIX_CRYPTO);
        if (pair.isEmpty()) {
            return "";
        }
        return pair + SUFFIX_CRYPTO;
    }

    public static String toTiingoCryptoTicker(String tsCode) {
        return stripSuffix(normalizeCrypto(tsCode), SUFFIX_CRYPTO).toLowerCase();
    }

    /**
     * 新闻入库与查询共用：用户输入 {@code BRK.A.US} 先规范成 {@code BRK-A.US}，
     * 再得到不带后缀的大写 ticker {@code BRK-A}。
     */
    public static String toNewsTickerToken(String raw) {
        String normalized = normalizeUsEquity(raw);
        return toTiingoUsTicker(normalized);
    }

    public static boolean isUsSuffix(String tsCode) {
        return trimToEmpty(tsCode).toUpperCase().endsWith(SUFFIX_US);
    }

    public static boolean isFxSuffix(String tsCode) {
        return trimToEmpty(tsCode).toUpperCase().endsWith(SUFFIX_FX);
    }

    public static boolean isCryptoSuffix(String tsCode) {
        return trimToEmpty(tsCode).toUpperCase().endsWith(SUFFIX_CRYPTO);
    }

    /**
     * 用户可能输入 {@code AAPL}、{@code BRK.A}、{@code BRK-A} 或 {@code BRK-A.US}。
     * 境内后缀 {@code .SH}/{@code .SZ}/{@code .OF} 等不算美股。
     */
    public static boolean looksLikeUsEquitySymbol(String raw) {
        String trimmed = trimToEmpty(raw).toUpperCase();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (trimmed.endsWith(SUFFIX_US)) {
            return true;
        }
        if (trimmed.endsWith(".SH") || trimmed.endsWith(".SZ") || trimmed.endsWith(".OF")
                || trimmed.endsWith(".HK") || trimmed.endsWith(SUFFIX_FX) || trimmed.endsWith(SUFFIX_CRYPTO)) {
            return false;
        }
        return trimmed.matches("[A-Z]{1,5}(-[A-Z0-9]{1,2})?")
                || trimmed.matches("[A-Z]{1,5}\\.[A-Z]{1,2}");
    }

    private static String shareClassDotToHyphen(String ticker) {
        int lastDot = ticker.lastIndexOf('.');
        if (lastDot <= 0 || lastDot == ticker.length() - 1) {
            return ticker;
        }
        return ticker.substring(0, lastDot) + "-" + ticker.substring(lastDot + 1);
    }

    private static String stripSuffix(String value, String suffix) {
        if (value.endsWith(suffix)) {
            return value.substring(0, value.length() - suffix.length());
        }
        return value;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
