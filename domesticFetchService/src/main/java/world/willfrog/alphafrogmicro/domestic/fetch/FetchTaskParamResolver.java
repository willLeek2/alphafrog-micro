package world.willfrog.alphafrogmicro.domestic.fetch;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.fetchcatalog.*;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchErrorCategory;

import java.util.*;

/**
 * 基于 JSON Catalog 配置的任务参数解析器。
 * <p>负责根据 {@link TaskVariantConfig#getParamDefs()} 从原始 taskParams 中提取参数、
 * 应用默认值、做类型转换（string/number/boolean）。
 * 对于带点号的参数名（如 trade_dates.start_date），支持嵌套 Map 取值。</p>
 *
 * <p>第七版起：如果派发消息带控制面已校验的 {@code resolved_params} 快照，直接使用；
 * 没有快照（旧消息/旧 v1 单任务）时按现有逻辑解析，并用目录定义做基础校验
 * （必填、类型、范围 min/max、取值集合 choices、互斥 conflictsWith、依赖 dependsOn、固定项 fixed），
 * 校验失败抛 {@link FetchTaskValidationException}（MISSING_REQUIRED_PARAM / INVALID_PARAM）。</p>
 *
 * @see FetchCatalogConfigLoader
 */
@Component
@Slf4j
public class FetchTaskParamResolver {

    private final FetchCatalogConfigLoader catalogLoader;

    public FetchTaskParamResolver(FetchCatalogConfigLoader catalogLoader) {
        this.catalogLoader = catalogLoader;
    }

    /**
     * 解析任务参数（旧接口保留）：应用默认值、类型转换，不校验。
     *
     * @param taskName    任务名称（如 index_quote）
     * @param taskSubType task_sub_type
     * @param taskParams  原始的 task_params Map
     * @return 解析后的参数 Map，已应用默认值和类型转换
     */
    public Map<String, Object> resolve(String taskName, int taskSubType, Map<String, Object> taskParams) {
        Map<String, Object> result = new LinkedHashMap<>();
        TaskVariantConfig variant = catalogLoader.findTaskVariant(taskName, taskSubType);
        if (variant == null) {
            log.warn("No task variant found for taskName={}, subType={}, returning raw params", taskName, taskSubType);
            if (taskParams != null) result.putAll(taskParams);
            return result;
        }

        if (variant.getParamDefs() != null) {
            for (Map.Entry<String, ParamDef> entry : variant.getParamDefs().entrySet()) {
                String key = entry.getKey();
                ParamDef def = entry.getValue();
                Object value = getNestedValue(taskParams, key);
                if (value == null && "index_batch_limit".equals(key)) {
                    value = getNestedValue(taskParams, "index_limit");
                }
                if (value == null && "index_batch_limit".equals(key)) {
                    value = getNestedValue(taskParams, "limit");
                }
                if (value == null) {
                    value = def.getDefaultValue();
                }
                Object converted = convertType(value, def.getType());
                result.put(key, converted);
            }
        }
        // 保留 paramDefs 中未定义但 taskParams 中存在的额外字段
        if (taskParams != null) {
            for (Map.Entry<String, Object> entry : taskParams.entrySet()) {
                if (!result.containsKey(entry.getKey())) {
                    result.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return result;
    }

    /**
     * 执行入口使用的参数解析：优先消费控制面下发的 resolved_params；没有时按目录定义解析并校验。
     *
     * @param taskName       任务名称
     * @param taskSubType    子类型
     * @param taskParams     原始 task_params（兼容旧字段、附加字段）
     * @param resolvedParams 控制面下发的已解析参数快照，可为 null
     * @return 最终用于调用数据源的参数 Map
     * @throws FetchTaskValidationException 本地参数校验失败
     */
    public Map<String, Object> resolveForExecution(String taskName,
                                                   int taskSubType,
                                                   Map<String, Object> taskParams,
                                                   Map<String, Object> resolvedParams) {
        if (resolvedParams != null && !resolvedParams.isEmpty()) {
            Map<String, Object> merged = new LinkedHashMap<>();
            if (taskParams != null) {
                merged.putAll(taskParams);
            }
            merged.putAll(resolvedParams);
            // 兼容带点键的解析结果：resolved 里若只有 trade_dates.start_date，也补一份扁平键 start_date
            for (Map.Entry<String, Object> entry : resolvedParams.entrySet()) {
                String key = entry.getKey();
                if (key != null && key.contains(".")) {
                    String leaf = key.substring(key.lastIndexOf('.') + 1);
                    merged.putIfAbsent(leaf, entry.getValue());
                }
            }
            return merged;
        }
        Map<String, Object> resolved = resolve(taskName, taskSubType, taskParams);
        validateResolvedParams(taskName, taskSubType, resolved);
        return resolved;
    }

    /**
     * 按参数定义校验解析后的参数，并应用 fixed 固定项。
     * 找不到目录定义（例如 RAG/Tiingo 以外自定义任务）时跳过校验。
     */
    public void validateResolvedParams(String taskName, int taskSubType, Map<String, Object> resolved) {
        TaskVariantConfig variant = catalogLoader.findTaskVariant(taskName, taskSubType);
        if (variant == null) {
            return;
        }
        Map<String, Object> params = resolved != null ? resolved : new LinkedHashMap<>();
        Map<String, ParamDef> defs = variant.getParamDefs() != null
                ? variant.getParamDefs() : Collections.emptyMap();

        // 1) 固定项：按定义值写入（覆盖用户传入值）
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            ParamDef def = entry.getValue();
            if (def != null && def.isFixed()) {
                Object fixedValue = def.effectiveFixedValue();
                if (fixedValue != null) {
                    params.put(entry.getKey(), fixedValue);
                }
            }
        }

        // 2) 必填参数：requiredParams 中每一项（含分组展开）都必须有非空值
        List<String> required = variant.getRequiredParams() != null
                ? variant.getRequiredParams() : Collections.emptyList();
        for (String rawName : required) {
            List<String> names = expandParamNames(taskName, rawName);
            for (String name : names) {
                if (!isProvided(getValue(params, name))) {
                    throw new FetchTaskValidationException(FetchErrorCategory.MISSING_REQUIRED_PARAM,
                            rawName, "缺必填参数: " + rawName);
                }
            }
        }

        // 3) 每个已提供参数的类型、范围、取值集合、互斥、依赖校验
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            String key = entry.getKey();
            ParamDef def = entry.getValue();
            if (def == null) {
                continue;
            }
            Object value = getValue(params, key);
            if (!isProvided(value)) {
                continue;
            }
            validateType(taskName, key, def, value);
            validateRangeAndChoices(key, def, value);
            validateConflictsAndDepends(taskName, key, def, params);
        }
    }

    private void validateType(String taskName, String key, ParamDef def, Object value) {
        if ("number".equals(def.getType())) {
            if (toDouble(value) == null) {
                throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM,
                        key, "参数 " + key + " 必须是数字，当前值: " + value);
            }
        }
    }

    private void validateRangeAndChoices(String key, ParamDef def, Object value) {
        Double numeric = toDouble(value);
        Double min = def.getMin();
        Double max = def.getMax();
        if (numeric != null) {
            if (min != null && numeric < min) {
                throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM,
                        key, "参数 " + key + " 取值 " + numeric + " 小于下限 " + min);
            }
            if (max != null && numeric > max) {
                throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM,
                        key, "参数 " + key + " 取值 " + numeric + " 大于上限 " + max);
            }
        }
        List<Object> choices = def.getChoices();
        if (choices != null && !choices.isEmpty()) {
            boolean matched = false;
            for (Object choice : choices) {
                if (valuesEqual(choice, value)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM,
                        key, "参数 " + key + " 取值 " + value + " 不在允许取值集合 " + choices + " 中");
            }
        }
    }

    private void validateConflictsAndDepends(String taskName, String key, ParamDef def, Map<String, Object> params) {
        List<String> conflicts = def.getConflictsWith();
        if (conflicts != null) {
            for (String otherRaw : conflicts) {
                for (String other : expandParamNames(taskName, otherRaw)) {
                    if (other.equals(key)) {
                        continue;
                    }
                    if (isProvided(getValue(params, other))) {
                        throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM,
                                key, "参数 " + key + " 与 " + other + " 互斥，不能同时提供");
                    }
                }
            }
        }
        List<String> dependsOn = def.getDependsOn();
        if (dependsOn != null) {
            for (String depRaw : dependsOn) {
                boolean satisfied = false;
                for (String dep : expandParamNames(taskName, depRaw)) {
                    if (isProvided(getValue(params, dep))) {
                        satisfied = true;
                        break;
                    }
                }
                if (!satisfied) {
                    throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM,
                            key, "参数 " + key + " 依赖参数 " + depRaw + "，请同时提供");
                }
            }
        }
    }

    private List<String> expandParamNames(String taskName, String name) {
        if (name == null || name.isBlank()) {
            return Collections.emptyList();
        }
        try {
            Collection<String> resolved = catalogLoader.resolveParamNames(taskName, Collections.singletonList(name));
            if (resolved != null && !resolved.isEmpty()) {
                return new ArrayList<>(resolved);
            }
        } catch (Exception e) {
            log.debug("resolveParamNames 失败 taskName={} name={}: {}", taskName, name, e.getMessage());
        }
        return Collections.singletonList(name);
    }

    private boolean isProvided(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String s) {
            return !s.trim().isEmpty();
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        return true;
    }

    private Object getValue(Map<String, Object> params, String name) {
        if (params == null || name == null) {
            return null;
        }
        if (params.containsKey(name)) {
            return params.get(name);
        }
        return getNestedValue(params, name);
    }

    private Double toDouble(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean valuesEqual(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.equals(b)) {
            return true;
        }
        Double da = toDouble(a);
        Double db = toDouble(b);
        if (da != null && db != null) {
            return Double.compare(da, db) == 0;
        }
        return String.valueOf(a).trim().equals(String.valueOf(b).trim());
    }

    /**
     * 从可能的嵌套 Map 中按点号分隔的键路径取值。
     * <p>例如 key="trade_dates.start_date" 会从 map.get("trade_dates")、2级 map 中取 "start_date"。</p>
     */
    private Object getNestedValue(Map<String, Object> map, String key) {
        if (map == null) return null;
        if (key.contains(".")) {
            String[] parts = key.split("\\.");
            Object current = map;
            for (String part : parts) {
                if (current instanceof Map<?, ?> m) {
                    current = m.get(part);
                } else {
                    return null;
                }
            }
            return current;
        }
        return map.get(key);
    }

    /**
     * 根据 paramDef 中的 type 字段将值转为目标类型。
     *
     * @param value 待转换的原始值
     * @param type  目标类型，可为 number / boolean / string
     * @return 转换后的值，转换失败时原样返回
     */
    private Object convertType(Object value, String type) {
        if (value == null) return null;
        if (type == null) return value;
        return switch (type) {
            case "number" -> {
                if (value instanceof Number n) yield n.intValue();
                try {
                    yield Integer.parseInt(value.toString().trim());
                } catch (NumberFormatException e) {
                    yield value;
                }
            }
            case "boolean" -> {
                if (value instanceof Boolean b) yield b;
                yield Boolean.parseBoolean(value.toString().trim());
            }
            case "string" -> value.toString();
            default -> value;
        };
    }
}
