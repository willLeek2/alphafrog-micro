package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * 结果快照冻结原文用的无空白、键按 Unicode 码点排序的 JSON。
 */
public final class ResultSnapshotJson {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ResultSnapshotJson() {
    }

    public static String formatNav(BigDecimal value) {
        if (value == null) {
            return "";
        }
        return value.setScale(6, RoundingMode.HALF_UP).toPlainString();
    }

    public static String formatRatio(BigDecimal value) {
        return value.setScale(8, RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * 能解析成 JSON 对象则按码点排序后重写；否则按原文字符串写入。
     */
    public static String canonicalizeJsonValue(String raw) {
        if (raw == null || raw.isEmpty()) {
            return FrozenInputCanonicalizer.quoted("");
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node != null && node.isObject()) {
                return writeNode(node);
            }
        } catch (Exception ignored) {
            // 按原文当字符串。
        }
        return FrozenInputCanonicalizer.quoted(raw);
    }

    public static String writeNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? "true" : "false";
        }
        if (node.isNumber()) {
            return node.numberValue().toString();
        }
        if (node.isTextual()) {
            return FrozenInputCanonicalizer.quoted(node.textValue());
        }
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            sb.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(writeNode(node.get(i)));
            }
            sb.append(']');
            return sb.toString();
        }
        Map<String, String> fields = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            fields.put(name, writeNode(node.get(name)));
        }
        return FrozenInputCanonicalizer.writeEncodedObject(fields);
    }
}
