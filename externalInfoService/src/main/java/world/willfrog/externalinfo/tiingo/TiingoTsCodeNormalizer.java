package world.willfrog.externalinfo.tiingo;

/**
 * 与 market-persistence 同名工具对齐的新闻 ticker 规范化。
 * 本模块不依赖 market-persistence，只复制新闻查询需要的 toNewsTickerToken。
 */
public final class TiingoTsCodeNormalizer {

    public static final String SUFFIX_US = ".US";

    private TiingoTsCodeNormalizer() {
    }

    /**
     * 新闻入库与查询共用：用户输入 {@code BRK.A.US} 先规范成 {@code BRK-A.US}，
     * 再得到不带后缀的大写 ticker {@code BRK-A}。
     */
    public static String toNewsTickerToken(String raw) {
        String normalized = normalizeUsEquity(raw);
        if (normalized.endsWith(SUFFIX_US)) {
            return normalized.substring(0, normalized.length() - SUFFIX_US.length());
        }
        return normalized;
    }

    static String normalizeUsEquity(String raw) {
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

    private static String shareClassDotToHyphen(String ticker) {
        int lastDot = ticker.lastIndexOf('.');
        if (lastDot <= 0 || lastDot == ticker.length() - 1) {
            return ticker;
        }
        return ticker.substring(0, lastDot) + "-" + ticker.substring(lastDot + 1);
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
