package world.willfrog.agent.platform.form;

import java.util.List;

/**
 * 形态冻结结果：冻结记录 + 三个传给专属语句的可空参数 + 待追加事件。
 *
 * <p>三个可空参数的空值统一用 null 表示（空白字符串由协调器先规范成 null）：</p>
 * <ul>
 *   <li>{@code promptBusinessNameParam}：仅技能形态生效（业务标识非空且不是默认 {@code alphafrog.agent}）时有值，
 *       旧形态为 null，不写也不删顶层 {@code prompt_business_name}；</li>
 *   <li>{@code debugOverrideJsonParam}：调试覆盖时为 {@code "true"}（JSON 布尔文本），其余为 null；</li>
 *   <li>{@code allowedToolsJson}：技能形态要写入的 {@code allowed_tools} 交集 JSON 数组文本，旧形态为 null
 *       （旧形态不重写角色权限快照）。</li>
 * </ul>
 */
public record FreezeOutcome(FormExperimentRecord formExperiment,
                            String promptBusinessNameParam,
                            String debugOverrideJsonParam,
                            String allowedToolsJson,
                            List<PendingRunEvent> pendingEvents) {

    public FreezeOutcome {
        pendingEvents = pendingEvents == null ? List.of() : List.copyOf(pendingEvents);
    }

    /** 只带冻结记录、没有待追加事件的简单结果。 */
    public static FreezeOutcome of(FormExperimentRecord formExperiment, String promptBusinessNameParam,
                                   String debugOverrideJsonParam, String allowedToolsJson) {
        return new FreezeOutcome(formExperiment, promptBusinessNameParam, debugOverrideJsonParam,
                allowedToolsJson, List.of());
    }
}
