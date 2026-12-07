package world.willfrog.agentlangchain.extension;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次模型调用的稳定身份，供验收扩展按身份回答「这一次调用用哪个模型」。
 *
 * <p>身份由「阶段 + 一组域字段」组成，跨进程重启也是同一个值：同一个分段被重做时报上来的身份不变，
 * 扩展因此能给出与上一次相同的那一次调用。阶段是 {@link Stage}；域字段按阶段不同：</p>
 * <ul>
 *   <li>{@link Stage#PLANNING}：{@code planAttempt}（第几次规划尝试）、{@code planPhase}
 *       （{@code strategy} 或 {@code todos}）。</li>
 *   <li>{@link Stage#NODE}：{@code planGeneration}、{@code nodeId}、{@code nodeAttempt}、
 *       {@code segmentSequence}、{@code modelTurn}（这一段里的第几次模型回合）。</li>
 *   <li>{@link Stage#ANSWER}：{@code planGeneration}。</li>
 *   <li>{@link Stage#JUDGE}：{@code planGeneration}、{@code decisionIndex}。</li>
 * </ul>
 *
 * <p>这是生产源码里的中立类型：它只说「哪一次调用」，不知道任何测试预置数据的内容。默认扩展实现
 * 对这个身份不做任何事，普通请求的调用点因此不必为它分叉。域字段的值一律是字符串，组装时按
 * 字段名排序，同一组字段无论怎么传进来，写出来的文本都是同一个。</p>
 */
public record ModelCallIdentity(String runId, Stage stage, Map<String, String> scope) {

    /** 调用发生在哪一段。 */
    public enum Stage {
        PLANNING,
        NODE,
        ANSWER,
        JUDGE
    }

    /** 身份里允许出现的域字段名：写错当场拒绝，不留「拼错了所以永远对不上」的口子。 */
    public static final Set<String> SCOPE_KEYS = Set.of(
            "planGeneration", "planAttempt", "planPhase", "nodeId", "nodeAttempt",
            "segmentSequence", "modelTurn", "decisionIndex");

    public ModelCallIdentity {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("调用身份必须带 runId");
        }
        if (stage == null) {
            throw new IllegalArgumentException("调用身份必须带阶段：" + runId);
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        if (scope != null) {
            List<String> keys = new ArrayList<>(scope.keySet());
            keys.sort(Comparator.naturalOrder());
            for (String key : keys) {
                String value = scope.get(key);
                if (key == null || key.isBlank()) {
                    throw new IllegalArgumentException("调用身份的域字段名不能为空：" + runId);
                }
                if (!SCOPE_KEYS.contains(key)) {
                    throw new IllegalArgumentException("调用身份里有认不出的域字段 " + key + "：" + runId);
                }
                if (value == null || value.isBlank()) {
                    throw new IllegalArgumentException("调用身份的域字段 " + key + " 没有值：" + runId);
                }
                normalized.put(key, value);
            }
        }
        scope = Map.copyOf(normalized);
    }

    /** 规划那两次调用（先策略、再待办清单）。 */
    public static ModelCallIdentity planning(String runId, int planGeneration, int planAttempt, String phase) {
        return new ModelCallIdentity(runId, Stage.PLANNING, Map.of(
                "planGeneration", Integer.toString(planGeneration),
                "planAttempt", Integer.toString(planAttempt),
                "planPhase", phase));
    }

    /** 一个节点分段的第几次模型回合。 */
    public static ModelCallIdentity nodeSegment(String runId,
                                                int planGeneration,
                                                String nodeId,
                                                int nodeAttempt,
                                                int segmentSequence,
                                                int modelTurn) {
        return new ModelCallIdentity(runId, Stage.NODE, Map.of(
                "planGeneration", Integer.toString(planGeneration),
                "nodeId", nodeId,
                "nodeAttempt", Integer.toString(nodeAttempt),
                "segmentSequence", Integer.toString(segmentSequence),
                "modelTurn", Integer.toString(modelTurn)));
    }

    /** 写最终答案这一次。 */
    public static ModelCallIdentity answer(String runId, int planGeneration) {
        return new ModelCallIdentity(runId, Stage.ANSWER, Map.of(
                "planGeneration", Integer.toString(planGeneration)));
    }

    /** 图判定这一次。 */
    public static ModelCallIdentity judge(String runId, int planGeneration, int decisionIndex) {
        return new ModelCallIdentity(runId, Stage.JUDGE, Map.of(
                "planGeneration", Integer.toString(planGeneration),
                "decisionIndex", Integer.toString(decisionIndex)));
    }

    /** 日志与证据里的写法：{@code stage=node;nodeId=n1;planGeneration=0;...}，字段名按字母序。 */
    public String describe() {
        StringBuilder text = new StringBuilder("stage=").append(stage.name().toLowerCase());
        scope.keySet().stream().sorted().forEach(key -> text.append(';').append(key).append('=').append(scope.get(key)));
        return text.toString();
    }
}
