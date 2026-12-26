package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 把冻结输入写成无空白、键有序的紧凑 JSON，并对 UTF-8 字节做 SHA-256。
 */
public final class FrozenInputCanonicalizer {
    public static final DateTimeFormatter DECISION_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    public static final Comparator<String> CODE_POINT_ORDER = FrozenInputCanonicalizer::compareCodePoints;
    private static final Comparator<FrozenInput.FrozenRuleVersion> RANK_ORDER =
            Comparator.comparingInt(FrozenInput.FrozenRuleVersion::rank);
    private static final Comparator<FrozenInput.FrozenTarget> TARGET_ORDER =
            Comparator.comparing(FrozenInput.FrozenTarget::symbol, CODE_POINT_ORDER)
                    .thenComparing(FrozenInput.FrozenTarget::symbolType, CODE_POINT_ORDER);

    private FrozenInputCanonicalizer() {
    }

    public static String canonicalize(FrozenInput input) {
        Map<String, String> root = new TreeMap<>(CODE_POINT_ORDER);
        root.put("costs", writeCosts(input.costs()));
        root.put("dataCutoffDate", quote(nullToEmpty(input.dataCutoffDate())));
        root.put("dataSnapshotId", quote(nullToEmpty(input.dataSnapshotId())));
        root.put("decisionTime", quote(formatDecisionTime(input)));
        root.put("initialCash", quote(formatAmount(input.initialCash())));
        root.put("ledgerCutoff", quote(nullToEmpty(input.ledgerCutoff())));
        root.put("priceChoice", quote(nullToEmpty(input.priceChoice())));
        root.put("range", writeRange(input.range()));
        root.put("ruleVersions", writeRuleVersions(input.ruleVersions()));
        root.put("silo", quote(nullToEmpty(input.silo())));
        root.put("targets", writeTargets(input.targets()));
        root.put("timezone", quote(nullToEmpty(input.timezone())));
        return writeObject(root);
    }

    public static String canonicalizeLiveCosts(FrozenInput.FrozenCosts costs, String priceChoice) {
        Map<String, String> fields = costFields(costs);
        fields.put("priceChoice", quote(nullToEmpty(priceChoice)));
        return writeObject(fields);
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

    private static String writeCosts(FrozenInput.FrozenCosts costs) {
        return writeObject(costFields(costs));
    }

    private static Map<String, String> costFields(FrozenInput.FrozenCosts costs) {
        Map<String, String> fields = new TreeMap<>(CODE_POINT_ORDER);
        if (costs == null) {
            return fields;
        }
        putQuantity(fields, "ashareLotSize", costs.ashareLotSize());
        putQuantity(fields, "ashareLotStep", costs.ashareLotStep());
        putRate(fields, "ashareLimitPct", costs.ashareLimitPct());
        fields.put("feeAmountBySymbol", writeDecimalMap(costs.feeAmountBySymbol(), true));
        fields.put("feeBySymbol", writeDecimalMap(costs.feeBySymbol(), false));
        putRate(fields, "slippage", costs.slippage());
        putQuantity(fields, "starLotSize", costs.starLotSize());
        putQuantity(fields, "starLotStep", costs.starLotStep());
        putRate(fields, "starLimitPct", costs.starLimitPct());
        putRate(fields, "taxRate", costs.taxRate());
        return fields;
    }

    private static void putQuantity(Map<String, String> fields, String key, BigDecimal value) {
        if (value == null) {
            return;
        }
        fields.put(key, quote(formatQuantity(value)));
    }

    private static void putRate(Map<String, String> fields, String key, BigDecimal value) {
        if (value == null) {
            return;
        }
        fields.put(key, quote(formatRate(value)));
    }

    private static String writeRange(FrozenInput.FrozenRange range) {
        Map<String, String> fields = new TreeMap<>(CODE_POINT_ORDER);
        if (range != null) {
            fields.put("fromDate", quote(nullToEmpty(range.fromDate())));
            fields.put("toDate", quote(nullToEmpty(range.toDate())));
        }
        return writeObject(fields);
    }

    private static String writeRuleVersions(List<FrozenInput.FrozenRuleVersion> ruleVersions) {
        List<FrozenInput.FrozenRuleVersion> sorted = new ArrayList<>(
                ruleVersions == null ? List.of() : ruleVersions);
        sorted.sort(RANK_ORDER);
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            FrozenInput.FrozenRuleVersion rule = sorted.get(i);
            Map<String, String> fields = new TreeMap<>(CODE_POINT_ORDER);
            fields.put("rank", Integer.toString(rule.rank()));
            fields.put("ruleId", quote(nullToEmpty(rule.ruleId())));
            fields.put("version", quote(nullToEmpty(rule.version())));
            sb.append(writeObject(fields));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String writeTargets(List<FrozenInput.FrozenTarget> targets) {
        List<FrozenInput.FrozenTarget> sorted = new ArrayList<>(targets == null ? List.of() : targets);
        sorted.sort(TARGET_ORDER);
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            FrozenInput.FrozenTarget target = sorted.get(i);
            Map<String, String> fields = new TreeMap<>(CODE_POINT_ORDER);
            fields.put("symbol", quote(nullToEmpty(target.symbol())));
            fields.put("symbolType", quote(nullToEmpty(target.symbolType())));
            fields.put("weight", quote(formatWeight(target.weight())));
            sb.append(writeObject(fields));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String writeDecimalMap(Map<String, BigDecimal> values, boolean amount) {
        Map<String, String> fields = new TreeMap<>(CODE_POINT_ORDER);
        if (values != null) {
            for (Map.Entry<String, BigDecimal> entry : values.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                String encoded = amount ? formatAmount(entry.getValue()) : formatRate(entry.getValue());
                fields.put(entry.getKey(), quote(encoded));
            }
        }
        return writeObject(fields);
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

    private static String formatDecisionTime(FrozenInput input) {
        return formatOffsetDateTime(input.decisionTime());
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
