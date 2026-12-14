package world.willfrog.agent.platform.display;

/**
 * 面向用户展示文本的安全清洗与截断工具。
 *
 * <p>所有截断都按 Unicode 码点计算，不按 UTF-16 下标硬切，因此占两个编码单元的表情符号
 * 不会被切成落单的代理字符。</p>
 */
public final class DisplayTextTruncator {

    /** 检索查询词的核心窗口长度（码点）。 */
    public static final int QUERY_MAX_CODE_POINTS = 28;
    /** 单行展示摘要的最大 UTF-16 长度（与网关 boundedDisplayText 的上限一致）。 */
    public static final int SUMMARY_MAX_UTF16_UNITS = 256;
    public static final String ELLIPSIS = "…";

    private static final String[] BREAK_PUNCTUATION = {
            "，", "。", "、", "；", "：", "！", "？", ",", ";", ":", "!", "?", "（", "）", "(", ")",
            "「", "」", "『", "』", "【", "】", "[", "]", "—", "-"
    };
    private static final String[] SEARCH_SYNTAX_NOISE = {"\"", "'", "“", "”", "‘", "’"};

    private DisplayTextTruncator() {
    }

    /** 清洗多行空白与换行，得到单行文本。不做首尾空白裁剪以外的改动。 */
    public static String singleLine(String text) {
        if (text == null) {
            return null;
        }
        StringBuilder builder = new StringBuilder(text.length());
        boolean pendingSpace = false;
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)
                    || Character.isISOControl(codePoint)) {
                if (builder.length() > 0) {
                    pendingSpace = true;
                }
                continue;
            }
            if (pendingSpace) {
                builder.append(' ');
                pendingSpace = false;
            }
            builder.appendCodePoint(codePoint);
        }
        return builder.toString();
    }

    /** 清洗检索查询词：去换行与多余空白、去引号等冗余检索符号。 */
    public static String cleanSearchQuery(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw;
        for (String noise : SEARCH_SYNTAX_NOISE) {
            text = text.replace(noise, " ");
        }
        return singleLine(text);
    }

    /**
     * 按码点安全截断搜索词：超过 maxCodePoints 个码点时，优先在最后一个中文标点或空格处截断，
     * 其次在英文单词边界回退，最后才按码点窗口硬切，并补省略号。
     */
    public static String truncateQuery(String raw, int maxCodePoints) {
        String clean = cleanSearchQuery(raw);
        if (clean.isEmpty()) {
            return "";
        }
        int limit = Math.max(1, maxCodePoints);
        int totalCodePoints = clean.codePointCount(0, clean.length());
        if (totalCodePoints <= limit) {
            return clean;
        }
        int windowEnd = clean.offsetByCodePoints(0, limit);
        String window = clean.substring(0, windowEnd);
        int cutCodePoints = -1;
        int codePointIndex = 0;
        for (int index = 0; index < window.length(); ) {
            int codePoint = window.codePointAt(index);
            index += Character.charCount(codePoint);
            if (isBreakCodePoint(codePoint) && codePointIndex >= 4) {
                cutCodePoints = codePointIndex;
            }
            codePointIndex++;
        }
        if (cutCodePoints <= 0 && totalCodePoints > limit) {
            int next = clean.codePointAt(windowEnd);
            int last = window.codePointBefore(window.length());
            if (isWordCodePoint(next) && isWordCodePoint(last)) {
                int boundary = -1;
                int scanIndex = 0;
                int scanCodePoint = 0;
                for (int index = 0; index < window.length(); ) {
                    int codePoint = window.codePointAt(index);
                    index += Character.charCount(codePoint);
                    if (!isWordCodePoint(codePoint) && scanCodePoint >= 4) {
                        boundary = scanCodePoint;
                    }
                    scanCodePoint++;
                }
                if (boundary > 0) {
                    cutCodePoints = boundary;
                }
            }
        }
        if (cutCodePoints <= 0) {
            cutCodePoints = limit;
        }
        String prefix = clean.substring(0, clean.offsetByCodePoints(0, cutCodePoints));
        prefix = stripTrailingBreak(prefix);
        if (prefix.isEmpty()) {
            prefix = window;
        }
        return prefix + ELLIPSIS;
    }

    /** 按码点截断到最多 maxCodePoints 个码点，被截断时补省略号。 */
    public static String truncateCodePoints(String text, int maxCodePoints) {
        if (text == null) {
            return null;
        }
        int limit = Math.max(1, maxCodePoints);
        int total = text.codePointCount(0, text.length());
        if (total <= limit) {
            return text;
        }
        int end = text.offsetByCodePoints(0, limit);
        return text.substring(0, end) + ELLIPSIS;
    }

    /**
     * 把文本限制在 maxUtf16Units 个 UTF-16 编码单元以内；按码点截断并补省略号，
     * 不会留下半个代理对。
     */
    public static String boundUtf16(String text, int maxUtf16Units) {
        if (text == null) {
            return null;
        }
        int limit = Math.max(1, maxUtf16Units);
        if (text.length() <= limit) {
            return text;
        }
        int budget = limit - ELLIPSIS.length();
        if (budget <= 0) {
            return ELLIPSIS.substring(0, limit);
        }
        int index = 0;
        int lastFittingEnd = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            int width = Character.charCount(codePoint);
            if (index + width > budget) {
                break;
            }
            index += width;
            lastFittingEnd = index;
        }
        if (lastFittingEnd == 0) {
            return ELLIPSIS.substring(0, Math.min(limit, ELLIPSIS.length()));
        }
        return text.substring(0, lastFittingEnd) + ELLIPSIS;
    }

    private static boolean isBreakCodePoint(int codePoint) {
        if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
            return true;
        }
        String value = new String(Character.toChars(codePoint));
        for (String punctuation : BREAK_PUNCTUATION) {
            if (punctuation.equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWordCodePoint(int codePoint) {
        if (codePoint > 0x7F) {
            // 中文等非 ASCII 文字没有空格分词，按码点硬切不算切断英文单词。
            return false;
        }
        return Character.isLetterOrDigit(codePoint) || codePoint == '_';
    }

    private static String stripTrailingBreak(String text) {
        int end = text.length();
        while (end > 0) {
            int codePoint = text.codePointBefore(end);
            if (!isBreakCodePoint(codePoint)) {
                break;
            }
            end -= Character.charCount(codePoint);
        }
        return text.substring(0, end);
    }
}
