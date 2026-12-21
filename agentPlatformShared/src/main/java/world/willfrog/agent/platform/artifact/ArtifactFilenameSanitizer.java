package world.willfrog.agent.platform.artifact;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把乱码或占位文件名改成可读中文展示名，磁盘路径和入库主键仍用原始文件名。
 *
 * <p>先去掉 {@code .meta.json} 这类复合后缀，再判断去掉后缀后的主体。命中乱码规则时
 * 按扩展名类别加序号，例如 {@code 分析图表_1.png}；本身可读的名字保持不变。同一次
 * 运行出现相同展示名时，只对 {@link Sequence} 登记过的自生名递增尾序号，其余可读名追加 {@code _2}。</p>
 */
public final class ArtifactFilenameSanitizer {

    private static final Pattern UUID = Pattern.compile(
            "^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
                    + "|[0-9a-fA-F]{32})$");
    private static final Pattern HEX = Pattern.compile("^[0-9a-fA-F]{8,}$");
    private static final Pattern HEX_LETTER = Pattern.compile("[a-fA-F]");
    private static final Pattern RUN_OUTPUT_HEX = Pattern.compile("^run_output_[0-9a-fA-F]{8,}$");
    private static final Pattern ADV_HEX = Pattern.compile("^adv-[0-9a-fA-F]{8,}$");
    private static final Pattern PYTHON_SCRIPT_HEX = Pattern.compile("^python_script_[0-9a-fA-F]{32}$");
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "^(untitled|image|plot|figure|output|tmp|result)(?:[_-]?\\d+)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HAS_CJK = Pattern.compile("[\\p{IsHan}]");
    private static final Pattern MIXED_RANDOM = Pattern.compile("^[A-Za-z0-9]{10,}$");
    private static final Pattern CALENDAR_AT_START = Pattern.compile("^(?:19|20)\\d{2}");
    private static final Pattern CALENDAR_AT_END = Pattern.compile(
            "(?:19|20)\\d{2}(?:q[1-4]|\\d{2}(?:\\d{2})?)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAILING_INDEX = Pattern.compile("^(.*)_(\\d+)$");

    private ArtifactFilenameSanitizer() {
    }

    /** 按类别累计序号，一次运行或一次收割共用一个实例。 */
    public static final class Sequence {
        private final Map<String, Integer> counters = new HashMap<>();
        private final Set<String> generatedNames = new HashSet<>();

        public String next(String prefix, String extension) {
            int n = counters.merge(prefix, 1, Integer::sum);
            String name = prefix + "_" + n + extension;
            generatedNames.add(name);
            return name;
        }

        private boolean generated(String name) {
            return generatedNames.contains(name);
        }

        private void rememberGenerated(String name) {
            generatedNames.add(name);
        }
    }

    public static String extensionOf(String filename) {
        String name = filename == null ? "" : filename;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String base = slash >= 0 ? name.substring(slash + 1) : name;
        String lower = base.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".meta.json")) {
            return base.substring(base.length() - ".meta.json".length());
        }
        int dot = base.lastIndexOf('.');
        if (dot <= 0 || dot == base.length() - 1) {
            return "";
        }
        return base.substring(dot);
    }

    public static String stemOf(String filename) {
        String name = filename == null ? "" : filename;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String base = slash >= 0 ? name.substring(slash + 1) : name;
        String ext = extensionOf(base);
        if (ext.isEmpty() || base.length() <= ext.length()) {
            return base;
        }
        return base.substring(0, base.length() - ext.length());
    }

    public static boolean needsSanitize(String filename) {
        String stem = stemOf(filename);
        if (stem == null || stem.isBlank()) {
            return true;
        }
        if (UUID.matcher(stem).matches()
                || isHashLikeHex(stem)
                || RUN_OUTPUT_HEX.matcher(stem).matches()
                || ADV_HEX.matcher(stem).matches()
                || PYTHON_SCRIPT_HEX.matcher(stem).matches()
                || PLACEHOLDER.matcher(stem).matches()) {
            return true;
        }
        if (HAS_CJK.matcher(stem).find()) {
            return false;
        }
        if (stem.contains("_") || stem.contains("-")) {
            return looksLikeUuidFragment(stem);
        }
        if (hasCalendarToken(stem)) {
            return false;
        }
        return MIXED_RANDOM.matcher(stem).matches()
                && containsDigit(stem)
                && containsLetter(stem);
    }

    public static String prefixFor(String filename) {
        String ext = extensionOf(filename).toLowerCase(Locale.ROOT);
        String stem = stemOf(filename);
        if (".meta.json".equals(ext)) {
            return "检索元数据";
        }
        if (ADV_HEX.matcher(stem).matches()) {
            return "检索数据";
        }
        return switch (ext) {
            case ".png", ".jpg", ".jpeg", ".svg" -> "分析图表";
            case ".csv", ".xlsx" -> "数据表格";
            case ".pdf" -> "分析报告";
            case ".py" -> "计算脚本";
            case ".json" -> "检索数据";
            default -> "补充文件";
        };
    }

    public static String pythonScriptDisplayName(int seq) {
        int n = seq > 0 ? seq : 1;
        return "计算脚本_" + n + ".py";
    }

    /**
     * 单次列表按输入顺序分配展示名：乱码按类别编号，可读名原样保留，然后处理重名。
     */
    public static List<String> assignDisplayNames(List<String> originals) {
        Sequence sequence = new Sequence();
        Set<String> used = new LinkedHashSet<>();
        List<String> result = new ArrayList<>(originals == null ? 0 : originals.size());
        if (originals == null) {
            return result;
        }
        for (String original : originals) {
            result.add(uniquify(toDisplayName(original, sequence), used, sequence));
        }
        return result;
    }

    public static String toDisplayName(String original, Sequence sequence) {
        String name = original == null ? "" : original;
        if (!needsSanitize(name)) {
            return name;
        }
        Sequence seq = sequence == null ? new Sequence() : sequence;
        return seq.next(prefixFor(name), extensionOf(name));
    }

    public static String uniquify(String displayName, Set<String> used) {
        return uniquify(displayName, used, null);
    }

    public static String uniquify(String displayName, Set<String> used, Sequence sequence) {
        String name = displayName == null || displayName.isBlank() ? "补充文件_1" : displayName;
        if (used.add(name)) {
            return name;
        }
        String ext = extensionOf(name);
        String stem = stemOf(name);
        boolean bumpGenerated = sequence != null && sequence.generated(name);
        String base;
        int i;
        if (bumpGenerated) {
            Matcher trailing = TRAILING_INDEX.matcher(stem);
            if (trailing.matches()) {
                try {
                    base = trailing.group(1);
                    i = Integer.parseInt(trailing.group(2)) + 1;
                } catch (NumberFormatException ignored) {
                    base = stem;
                    i = 2;
                }
            } else {
                base = stem;
                i = 2;
            }
        } else {
            base = stem;
            i = 2;
        }
        while (true) {
            String candidate = base + "_" + i + ext;
            if (used.add(candidate)) {
                if (bumpGenerated) {
                    sequence.rememberGenerated(candidate);
                }
                return candidate;
            }
            i++;
        }
    }

    public static String displayNameForPythonScript(String rawFileName, int seq) {
        if (needsSanitize(rawFileName)) {
            return pythonScriptDisplayName(seq);
        }
        return rawFileName;
    }

    private static boolean hasCalendarToken(String stem) {
        return CALENDAR_AT_START.matcher(stem).find() || CALENDAR_AT_END.matcher(stem).find();
    }

    private static boolean isHashLikeHex(String stem) {
        return HEX.matcher(stem).matches()
                && HEX_LETTER.matcher(stem).find()
                && !hasCalendarToken(stem);
    }

    private static boolean looksLikeUuidFragment(String stem) {
        String[] parts = stem.split("[-_]");
        for (String part : parts) {
            if (part.length() >= 8 && UUID.matcher(part).matches()) {
                return true;
            }
            if (part.length() >= 32 && HEX.matcher(part).matches()) {
                return true;
            }
        }
        // parallel-<uuid>-12
        return stem.matches("(?i).*[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}.*");
    }

    private static boolean containsDigit(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isDigit(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsLetter(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isLetter(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
