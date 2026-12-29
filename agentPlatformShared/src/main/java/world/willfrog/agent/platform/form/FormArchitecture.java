package world.willfrog.agent.platform.form;

import java.util.Objects;

/**
 * 形态三元组：工具形态（mode）+ 执行路径（planningMode）+ 提示词集合业务标识（promptBusinessName）。
 *
 * <p>三个字段一起决定一次运行的工具清单、执行路径与提示词集合，所以任一处合法值都要通过
 * {@link FormArchitectureValidator} 校验后才能使用。旧形态常量 {@link #legacy()} 是所有回退路径
 * 的安全默认值。</p>
 */
public record FormArchitecture(String mode, String planningMode, String promptBusinessName) {

    public static final String MODE_LEGACY_ALL_TOOLS = "LEGACY_ALL_TOOLS";
    public static final String MODE_SKILL_ON_DEMAND = "SKILL_ON_DEMAND";
    public static final String PLANNING_PLANNED = "planned";
    public static final String PLANNING_DIRECT = "direct";
    public static final String DEFAULT_PROMPT_BUSINESS_NAME = "alphafrog.agent";

    private static final FormArchitecture LEGACY =
            new FormArchitecture(MODE_LEGACY_ALL_TOOLS, PLANNING_PLANNED, DEFAULT_PROMPT_BUSINESS_NAME);

    public FormArchitecture {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(planningMode, "planningMode");
        Objects.requireNonNull(promptBusinessName, "promptBusinessName");
    }

    /** 旧形态三元组：全部工具 + 两阶段规划 + 默认业务场景标识。 */
    public static FormArchitecture legacy() {
        return LEGACY;
    }

    /** 工具档案编号：三段原样拼接，稳定可读。 */
    public String toolProfileId() {
        return mode + ":" + planningMode + ":" + promptBusinessName;
    }

    public boolean skillMode() {
        return MODE_SKILL_ON_DEMAND.equals(mode);
    }

    public boolean directPlanning() {
        return PLANNING_DIRECT.equals(planningMode);
    }

    /** 三元组的规范 JSON 文本（字段顺序固定）。 */
    public String toJson() {
        return "{\"mode\":\"" + escape(mode)
                + "\",\"planningMode\":\"" + escape(planningMode)
                + "\",\"promptBusinessName\":\"" + escape(promptBusinessName) + "\"}";
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
