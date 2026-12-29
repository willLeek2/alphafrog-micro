package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

/**
 * 读取根运行 ext 里的形态锁定结构：{@code form_experiment}、{@code prompt_business_name}、
 * {@code debug_override}、{@code form_create_state} 与根运行判定字段。
 *
 * <p>没有 {@code form_experiment} 的历史运行一律按旧形态默认值读取（行为不变）。严格读取
 * （工具权限校验用）在 {@code form_experiment} 存在但结构不可识别时抛出异常，由调用方失败关闭；
 * 宽松读取（选提示词集合、选执行路径用）退回旧形态默认值。</p>
 */
public final class RootFormLock {

    public static final String FORM_EXPERIMENT = "form_experiment";
    public static final String PROMPT_BUSINESS_NAME = "prompt_business_name";
    public static final String DEBUG_OVERRIDE = "debug_override";
    public static final String FORM_CREATE_STATE = "form_create_state";
    public static final String CREATE_STATE_PENDING = "PENDING";
    public static final String CHILD_RUN = "child_run";
    public static final String ROOT_RUN_ID = "root_run_id";
    public static final String DEFAULT_PROMPT_BUSINESS_NAME = FormArchitecture.DEFAULT_PROMPT_BUSINESS_NAME;

    private RootFormLock() {
    }

    /** 严格解析 ext JSON 文本为对象节点；非法时抛 IllegalArgumentException。 */
    public static JsonNode parseExtNode(ObjectMapper mapper, String extJson) {
        if (extJson == null || extJson.isBlank()) {
            throw new IllegalArgumentException("运行扩展信息为空");
        }
        try {
            JsonNode node = mapper.readTree(extJson);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("运行扩展信息不是 JSON 对象");
            }
            return node;
        } catch (IllegalArgumentException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException("运行扩展信息无法解析", failure);
        }
    }

    /** 严格解析 ext JSON 文本为 Map；非法或结构类型不对时抛 IllegalArgumentException。 */
    public static Map<String, Object> parseExtMapStrict(ObjectMapper mapper, String extJson) {
        JsonNode node = parseExtNode(mapper, extJson);
        try {
            Map<String, Object> ext = mapper.convertValue(node, new TypeReference<Map<String, Object>>() { });
            if (ext == null) {
                throw new IllegalArgumentException("运行扩展信息不是 JSON 对象");
            }
            return ext;
        } catch (IllegalArgumentException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException("运行扩展信息结构无效", failure);
        }
    }

    /** 根运行判定：子运行（child_run=true 或 root_run_id 指向别的运行）返回 false。 */
    public static boolean isRootRun(JsonNode ext, String runId) {
        if (ext == null || !ext.isObject()) {
            return true;
        }
        JsonNode child = ext.get(CHILD_RUN);
        if (child != null && (child.asBoolean(false)
                || (child.isTextual() && "true".equalsIgnoreCase(child.textValue().trim())))) {
            return false;
        }
        JsonNode rootId = ext.get(ROOT_RUN_ID);
        if (rootId != null && rootId.isTextual()) {
            String value = rootId.textValue().trim();
            if (!value.isEmpty() && !value.equals(runId)) {
                return false;
            }
        }
        return true;
    }

    public static boolean hasFormExperiment(JsonNode ext) {
        return ext != null && ext.isObject() && ext.has(FORM_EXPERIMENT) && !ext.get(FORM_EXPERIMENT).isNull();
    }

    public static JsonNode formExperiment(JsonNode ext) {
        return ext == null ? null : ext.get(FORM_EXPERIMENT);
    }

    /** 创建受理标记：RECEIVED 期间为 PENDING，受理完成后清除。 */
    public static String formCreateState(JsonNode ext) {
        JsonNode state = ext == null ? null : ext.get(FORM_CREATE_STATE);
        return state != null && state.isTextual() ? state.textValue() : "";
    }

    /** 调试覆盖以 form_experiment.debug_override 为权威；顶层键只作人工审计。 */
    public static boolean isDebugOverride(JsonNode ext) {
        JsonNode form = formExperiment(ext);
        if (form == null || !form.isObject()) {
            return false;
        }
        JsonNode flag = form.get(DEBUG_OVERRIDE);
        return flag != null && flag.isBoolean() && flag.booleanValue();
    }

    /**
     * 提示词集合业务标识读取顺序：显式顶层 {@code prompt_business_name}（非空）→
     * {@code form_experiment.applied.promptBusinessName} → 默认 {@code alphafrog.agent}。
     */
    public static String promptBusinessName(JsonNode ext) {
        if (ext != null && ext.isObject()) {
            JsonNode explicit = ext.get(PROMPT_BUSINESS_NAME);
            if (explicit != null && explicit.isTextual() && !explicit.textValue().isBlank()) {
                return explicit.textValue().trim();
            }
        }
        String applied = appliedText(ext, "promptBusinessName");
        if (applied != null && !applied.isBlank()) {
            return applied.trim();
        }
        return DEFAULT_PROMPT_BUSINESS_NAME;
    }

    /** 执行路径：锁定值 {@code direct} → direct；其余（含无锁定）→ planned。 */
    public static String planningMode(JsonNode ext) {
        String value = appliedText(ext, "planningMode");
        return FormArchitecture.PLANNING_DIRECT.equals(value)
                ? FormArchitecture.PLANNING_DIRECT
                : FormArchitecture.PLANNING_PLANNED;
    }

    public static boolean isDirectPlanning(JsonNode ext) {
        return FormArchitecture.PLANNING_DIRECT.equals(planningMode(ext));
    }

    /** 宽松读取锁定工具形态：无 form_experiment 或不可识别时按旧形态默认值。 */
    public static String lockedModeLenient(JsonNode ext) {
        String mode = appliedText(ext, "mode");
        if (FormArchitecture.MODE_SKILL_ON_DEMAND.equals(mode)) {
            return FormArchitecture.MODE_SKILL_ON_DEMAND;
        }
        return FormArchitecture.MODE_LEGACY_ALL_TOOLS;
    }

    public static boolean isSkillMode(JsonNode ext) {
        return FormArchitecture.MODE_SKILL_ON_DEMAND.equals(lockedModeLenient(ext));
    }

    /**
     * 严格读取锁定工具形态：没有 {@code form_experiment} 视为旧形态；存在但结构不对或
     * {@code applied.mode} 无法识别时抛 IllegalArgumentException，由调用方失败关闭。
     */
    public static String lockedModeStrict(Map<String, Object> ext) {
        if (ext == null || !ext.containsKey(FORM_EXPERIMENT)) {
            return FormArchitecture.MODE_LEGACY_ALL_TOOLS;
        }
        Object form = ext.get(FORM_EXPERIMENT);
        if (!(form instanceof Map<?, ?> formMap)) {
            throw new IllegalArgumentException("form_experiment 结构无效");
        }
        Object applied = formMap.get("applied");
        if (!(applied instanceof Map<?, ?> appliedMap)) {
            throw new IllegalArgumentException("form_experiment.applied 缺失");
        }
        Object mode = appliedMap.get("mode");
        if (mode instanceof String text
                && (FormArchitecture.MODE_LEGACY_ALL_TOOLS.equals(text)
                || FormArchitecture.MODE_SKILL_ON_DEMAND.equals(text))) {
            return text;
        }
        throw new IllegalArgumentException("form_experiment.applied.mode 无法识别");
    }

    /** 与 {@link #lockedModeStrict(Map)} 同口径判断是否技能形态。 */
    public static boolean isSkillModeStrict(Map<String, Object> ext) {
        return FormArchitecture.MODE_SKILL_ON_DEMAND.equals(lockedModeStrict(ext));
    }

    /**
     * 按运行编号读取根运行 ext：先读当前运行；当前 ext 的 {@code root_run_id} 非空且不等于
     * 当前运行编号时再读根运行行。读取或解析失败抛 IllegalArgumentException，由调用方决定失败关闭。
     */
    public static JsonNode resolveRootExt(AgentRunMapper runMapper, ObjectMapper mapper, String runId) {
        if (runtimeId(runId) || runMapper == null || mapper == null) {
            throw new IllegalArgumentException("缺少运行编号或读取依赖");
        }
        AgentRun current = runMapper.findById(runId);
        if (current == null) {
            throw new IllegalArgumentException("当前运行不存在");
        }
        JsonNode currentExt = parseExtNode(mapper, current.getExt());
        String rootId = rootRunIdOf(currentExt);
        if (!rootId.isEmpty() && !rootId.equals(runId)) {
            AgentRun root = runMapper.findById(rootId);
            if (root == null) {
                throw new IllegalArgumentException("根运行不存在");
            }
            return parseExtNode(mapper, root.getExt());
        }
        return currentExt;
    }

    /** 当前 ext 指向的根运行编号；没有 root_run_id 或等于自身时返回自身。 */
    public static String resolveRootRunId(JsonNode ext, String runId) {
        String root = rootRunIdOf(ext);
        return root.isEmpty() ? runId : root;
    }

    private static String rootRunIdOf(JsonNode ext) {
        if (ext == null || !ext.isObject()) {
            return "";
        }
        JsonNode node = ext.get(ROOT_RUN_ID);
        if (node == null || !node.isTextual()) {
            return "";
        }
        return node.textValue().trim();
    }

    private static boolean runtimeId(String runId) {
        return runId == null || runId.isBlank();
    }

    private static String appliedText(JsonNode ext, String field) {
        JsonNode form = formExperiment(ext);
        if (form == null || !form.isObject()) {
            return null;
        }
        JsonNode applied = form.get("applied");
        if (applied == null || !applied.isObject()) {
            return null;
        }
        JsonNode value = applied.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }
}
