package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Map;

/**
 * 把对象写成无空白、键有序的紧凑 JSON，并对 UTF-8 字节做 SHA-256。
 * 手动分仓结果快照用这里的规范化与哈希方法。
 */
public final class FrozenInputCanonicalizer {
    public static final DateTimeFormatter DECISION_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    public static final Comparator<String> CODE_POINT_ORDER = FrozenInputCanonicalizer::compareCodePoints;

    private FrozenInputCanonicalizer() {
    }

    public static String sha256Hex(String canonicalJson) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            hex.append(Character.forDigit((b >> 4) & 0xf, 16));
            hex.append(Character.forDigit(b & 0xf, 16));
        }
        return hex.toString();
    }

    public static String writeEncodedObject(Map<String, String> encodedFields) {
        return writeObject(encodedFields);
    }

    public static String quoted(String raw) {
        return quote(nullToEmpty(raw));
    }

    private static String writeObject(Map<String, String> encodedFields) {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, String> entry : encodedFields.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            writeEscaped(sb, entry.getKey());
            sb.append(':');
            sb.append(entry.getValue());
        }
        sb.append('}');
        return sb.toString();
    }

    private static String quote(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 2);
        writeEscaped(sb, raw);
        return sb.toString();
    }

    private static void writeEscaped(StringBuilder sb, String raw) {
        sb.append('"');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u");
                        String hex = Integer.toHexString(c);
                        sb.append("0000", 0, 4 - hex.length());
                        sb.append(hex);
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    public static String formatOffsetDateTime(java.time.OffsetDateTime value) {
        if (value == null) {
            return "";
        }
        return DECISION_TIME.format(value);
    }

    public static String formatWeight(BigDecimal weight) {
        if (weight == null) {
            return "0.00";
        }
        return weight.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    public static String formatAmount(BigDecimal amount) {
        if (amount == null) {
            return "0";
        }
        return amount.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    public static String formatRate(BigDecimal rate) {
        if (rate == null) {
            return "0";
        }
        BigDecimal stripped = rate.stripTrailingZeros();
        if (stripped.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        return stripped.toPlainString();
    }

    public static String formatQuantity(BigDecimal quantity) {
        return quantity.stripTrailingZeros().toBigIntegerExact().toString();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int cp1 = left.codePointAt(i);
            int cp2 = right.codePointAt(j);
            if (cp1 != cp2) {
                return Integer.compare(cp1, cp2);
            }
            i += Character.charCount(cp1);
            j += Character.charCount(cp2);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }
}
