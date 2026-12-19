package world.willfrog.alphafrogmicro.common.fetchcatalog;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * JSON 配置中参数定义的 POJO。
 * <p>每个参数定义对应 paramDefs Map 中的一个 value，key 即参数名称。
 * 描述一个参数的展示标签、功能说明、数据类型（string / number / boolean）、格式约束、
 * 默认值，以及取值范围（min/max）、允许取值集合（choices）、固定项（fixed/fixedValue）
 * 和参数间关系（conflictsWith/dependsOn）。</p>
 *
 * <p>旧目录 JSON 没有写新字段时，这些字段保持 {@code null}：
 * {@link #isFixed()} 返回 false，{@link #effectiveFixedValue()} 回退到 {@link #getDefaultValue()}，
 * 因此旧文件可以正常反序列化。</p>
 *
 * <p>示例 JSON片段：</p>
 * <pre>{@code
 * "start_date": {
 *   "label": "开始日期",
 *   "description": "日期范围的开始日期",
 *   "type": "string",
 *   "format": "yyyyMMdd",
 *   "default": null,
 *   "min": null,
 *   "max": null,
 *   "choices": null,
 *   "fixed": false,
 *   "fixedValue": null,
 *   "conflictsWith": [],
 *   "dependsOn": []
 * }
 * }</pre>
 *
 * @see TaskVariantConfig#getParamDefs()
 * @see TaskSetVariantConfig#getParamDefs()
 */
public class ParamDef {

    /** 参数展示标签，用于前端表单渲染 */
    @JsonProperty("label")
    private String label;

    /** 参数功能描述 */
    @JsonProperty("description")
    private String description;

    /** 参数数据类型，支持 string / number / boolean */
    @JsonProperty("type")
    private String type;

    /** 格式约束，如日期参数的 yyyyMMdd */
    @JsonProperty("format")
    private String format;

    /** 默认值，类型与 JSON 一致（可能为 String、Number、null 等） */
    @JsonProperty("default")
    private Object defaultValue;

    /** 数字下限（含）；为 null 表示不限制下限 */
    @JsonProperty("min")
    private Double min;

    /** 数字上限（含）；为 null 表示不限制上限 */
    @JsonProperty("max")
    private Double max;

    /** 允许取值集合；为 null 或空表示不限制取值 */
    @JsonProperty("choices")
    private List<Object> choices;

    /** 是否为固定项；缺省（null）按 false 处理，请用 {@link #isFixed()} 判断 */
    @JsonProperty("fixed")
    private Boolean fixed;

    /** 固定值；为 null 时回退到 {@link #defaultValue}（见 {@link #effectiveFixedValue()}） */
    @JsonProperty("fixedValue")
    private Object fixedValue;

    /** 互斥参数名列表：本参数与这些参数互斥（可以是精确键名，也可以是分组名前缀） */
    @JsonProperty("conflictsWith")
    private List<String> conflictsWith;

    /** 依赖参数名列表：本参数非空时，这些参数必须同时提供（可以是精确键名，也可以是分组名前缀） */
    @JsonProperty("dependsOn")
    private List<String> dependsOn;

    // ==================== 原有 5 个字段的 Getters & Setters ====================

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getFormat() {
        return format;
    }

    public void setFormat(String format) {
        this.format = format;
    }

    public Object getDefaultValue() {
        return defaultValue;
    }

    public void setDefaultValue(Object defaultValue) {
        this.defaultValue = defaultValue;
    }

    // ==================== 新增字段的 Getters & Setters ====================

    public Double getMin() {
        return min;
    }

    public void setMin(Double min) {
        this.min = min;
    }

    public Double getMax() {
        return max;
    }

    public void setMax(Double max) {
        this.max = max;
    }

    public List<Object> getChoices() {
        return choices;
    }

    public void setChoices(List<Object> choices) {
        this.choices = choices;
    }

    public Boolean getFixed() {
        return fixed;
    }

    public void setFixed(Boolean fixed) {
        this.fixed = fixed;
    }

    public Object getFixedValue() {
        return fixedValue;
    }

    public void setFixedValue(Object fixedValue) {
        this.fixedValue = fixedValue;
    }

    public List<String> getConflictsWith() {
        return conflictsWith;
    }

    public void setConflictsWith(List<String> conflictsWith) {
        this.conflictsWith = conflictsWith;
    }

    public List<String> getDependsOn() {
        return dependsOn;
    }

    public void setDependsOn(List<String> dependsOn) {
        this.dependsOn = dependsOn;
    }

    // ==================== 便捷方法 ====================

    /**
     * 是否为固定项。字段缺省（{@code null}）或非 {@code Boolean.TRUE} 时返回 false。
     *
     * @return 仅当 {@code fixed} 为 {@code Boolean.TRUE} 时返回 true
     */
    public boolean isFixed() {
        return Boolean.TRUE.equals(fixed);
    }

    /**
     * 固定项实际生效的固定值：{@code fixedValue} 非空时优先用它，否则回退到 {@code default}。
     *
     * @return 生效的固定值；两者都为空时返回 {@code null}
     */
    public Object effectiveFixedValue() {
        return fixedValue != null ? fixedValue : defaultValue;
    }
}
