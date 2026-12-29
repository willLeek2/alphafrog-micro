package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.regex.Pattern;

/**
 * 形态候选值的唯一校验函数：创建冻结、Racing 返回、补偿重评三条路径共用同一份规则。
 *
 * <p>任何字段缺失、类型错误、JSON 解析失败、组合不合法都判定为非法；调用方按路径处置
 * （普通路径回退旧形态并告警，离线指定候选路径拒绝创建）。</p>
 */
public final class FormArchitectureValidator {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern BUSINESS_NAME = Pattern.compile("[a-z0-9._-]{1,96}");

    private FormArchitectureValidator() {
    }

    /**
     * 校验结果：合法时 {@code architecture} 非空；非法时 {@code reason} 说明原因。
     */
    public record ValidationResult(boolean valid, FormArchitecture architecture, String reason) {
        static ValidationResult ok(FormArchitecture architecture) {
            return new ValidationResult(true, architecture, "");
        }

        static ValidationResult invalid(String reason) {
            return new ValidationResult(false, null, reason);
        }
    }

    /** 校验候选值 JSON 文本；解析失败、尾随内容或结构不符都按非法处理。 */
    public static ValidationResult validate(String valueJson) {
        if (valueJson == null || valueJson.isBlank()) {
            return ValidationResult.invalid("候选值为空");
        }
        JsonNode node;
        try {
            node = JSON.readTree(valueJson);
        } catch (Exception failure) {
            return ValidationResult.invalid("候选值不是合法 JSON");
        }
        if (node == null || node.isMissingNode() || node.isNull()) {
            return ValidationResult.invalid("候选值为空");
        }
        return validateNode(node);
    }

    /** 校验已解析的候选值节点（创建入口的调试覆盖值直接传解析后的对象）。 */
    public static ValidationResult validateNode(JsonNode node) {
        if (node == null || !node.isObject()) {
            return ValidationResult.invalid("候选值必须是 JSON 对象");
        }
        String mode = text(node, "mode");
        String planningMode = text(node, "planningMode");
        String businessName = text(node, "promptBusinessName");
        if (mode == null || mode.isBlank()) {
            return ValidationResult.invalid("候选值缺少 mode");
        }
        if (!FormArchitecture.MODE_LEGACY_ALL_TOOLS.equals(mode)
                && !FormArchitecture.MODE_SKILL_ON_DEMAND.equals(mode)) {
            return ValidationResult.invalid("mode 只能是 LEGACY_ALL_TOOLS 或 SKILL_ON_DEMAND");
        }
        if (planningMode == null || planningMode.isBlank()) {
            return ValidationResult.invalid("候选值缺少 planningMode");
        }
        if (!FormArchitecture.PLANNING_PLANNED.equals(planningMode)
                && !FormArchitecture.PLANNING_DIRECT.equals(planningMode)) {
            return ValidationResult.invalid("planningMode 只能是 planned 或 direct");
        }
        if (businessName == null || businessName.isBlank()) {
            return ValidationResult.invalid("候选值缺少 promptBusinessName");
        }
        if (!BUSINESS_NAME.matcher(businessName).matches()) {
            return ValidationResult.invalid("promptBusinessName 只能由小写字母、数字、点、下划线、连字符组成且长度 1 到 96");
        }
        if (FormArchitecture.MODE_LEGACY_ALL_TOOLS.equals(mode)) {
            if (!FormArchitecture.PLANNING_PLANNED.equals(planningMode)
                    || !FormArchitecture.DEFAULT_PROMPT_BUSINESS_NAME.equals(businessName)) {
                return ValidationResult.invalid("LEGACY_ALL_TOOLS 必须配 planningMode=planned 与 promptBusinessName=alphafrog.agent");
            }
        } else if (FormArchitecture.DEFAULT_PROMPT_BUSINESS_NAME.equals(businessName)) {
            return ValidationResult.invalid("SKILL_ON_DEMAND 不能使用默认业务标识 alphafrog.agent");
        }
        return ValidationResult.ok(new FormArchitecture(mode, planningMode, businessName));
    }

    /** 字段值是字符串时返回原值；缺失或非字符串返回 null（按类型错误处理）。 */
    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            return null;
        }
        return value.textValue();
    }
}
