package world.willfrog.agent.platform.tools;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 平台层按工具名查询计费规则档。
 *
 * <p>计费规则的成员名单登记在更高一层的工具登记表里；本模块不能依赖那一层，
 * 所以登记表在类加载时把查询函数绑定进来。未绑定或未登记的工具按 {@code DEFAULT} 计价。</p>
 */
public final class ToolCreditRuleLookup {

    /** 与工具登记表 {@code CreditRule} 同名的两档：DEFAULT、EXECUTE_PYTHON。 */
    public static final String DEFAULT = "DEFAULT";
    public static final String EXECUTE_PYTHON = "EXECUTE_PYTHON";

    private static final AtomicReference<Function<String, String>> RESOLVER =
            new AtomicReference<>(name -> DEFAULT);

    private static final AtomicReference<Function<String, Boolean>> EXEMPT_RESOLVER =
            new AtomicReference<>(name -> Boolean.FALSE);

    private ToolCreditRuleLookup() {
    }

    /** 由工具登记表在类加载时绑定；传入 null 会失败。 */
    public static void bind(Function<String, String> resolver) {
        RESOLVER.set(Objects.requireNonNull(resolver, "credit rule resolver"));
    }

    /** 由工具登记表在类加载时绑定计费豁免查询；传入 null 会失败。 */
    public static void bindExempt(Function<String, Boolean> resolver) {
        EXEMPT_RESOLVER.set(Objects.requireNonNull(resolver, "credit exempt resolver"));
    }

    /** 测试用：恢复成未绑定状态，所有工具都走 DEFAULT，计费豁免为 false。 */
    public static void reset() {
        RESOLVER.set(name -> DEFAULT);
        EXEMPT_RESOLVER.set(name -> Boolean.FALSE);
    }

    /**
     * 返回计费规则档名。空名字或未登记为 {@link #DEFAULT}。
     */
    public static String of(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return DEFAULT;
        }
        String rule = RESOLVER.get().apply(toolName);
        return rule == null || rule.isBlank() ? DEFAULT : rule;
    }

    /**
     * 该工具是否免按次工具执行计费。空名字或未登记为 false。
     */
    public static boolean isCreditExempt(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(EXEMPT_RESOLVER.get().apply(toolName));
    }
}
