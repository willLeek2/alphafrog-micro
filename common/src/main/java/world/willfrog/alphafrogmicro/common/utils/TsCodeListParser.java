package world.willfrog.alphafrogmicro.common.utils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 指数代码清单的统一解析规则，供任务展开端与任务执行端共同使用。
 *
 * <p>字段缺失、{@code null} 或整段空白字符串表示没有提供清单；其他输入必须是逗号分隔字符串或字符串集合。
 * 解析时去掉代码两端空白、统一转为大写，并按首次出现顺序去重。连续逗号、空白元素、空集合以及非字符串
 * 集合元素都会被拒绝，避免无效输入被静默丢弃后意外退回全量抓取。</p>
 */
public final class TsCodeListParser {

    private TsCodeListParser() {
    }

    /**
     * 解析指数代码清单。
     *
     * @param raw 逗号分隔字符串、字符串集合，或 {@code null}
     * @return 规范化后的代码清单；未提供清单时返回 {@code null}
     * @throws IllegalArgumentException 输入类型不支持、清单为空或包含空白元素
     */
    public static List<String> normalize(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof CharSequence text && text.toString().isBlank()) {
            return null;
        }

        List<String> tokens = new ArrayList<>();
        if (raw instanceof CharSequence text) {
            tokens.addAll(List.of(text.toString().split(",", -1)));
        } else if (raw instanceof Collection<?> collection) {
            for (Object item : collection) {
                if (!(item instanceof CharSequence)) {
                    throw new IllegalArgumentException("ts_codes 数组元素必须是字符串");
                }
                tokens.add(item.toString());
            }
        } else {
            throw new IllegalArgumentException("ts_codes 必须是逗号分隔字符串或字符串数组");
        }

        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("ts_codes 不能为空");
        }

        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String token : tokens) {
            String code = token.trim();
            if (code.isEmpty()) {
                throw new IllegalArgumentException("ts_codes 不能包含空白指数代码");
            }
            normalized.add(code.toUpperCase(Locale.ROOT));
        }
        return List.copyOf(normalized);
    }
}
