package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.fetchcatalog.FetchCatalogConfigLoader;
import world.willfrog.alphafrogmicro.common.fetchcatalog.ParamDef;
import world.willfrog.alphafrogmicro.common.fetchcatalog.TaskSetVariantConfig;
import world.willfrog.alphafrogmicro.common.fetchcatalog.TaskVariantConfig;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 抓取任务参数的统一解析与校验服务（单一入口，预览、创建、执行派发共用）。
 *
 * <p>数据来源是 {@link FetchCatalogConfigLoader} 加载的任务目录定义，用到的参数定义字段有：
 * 必填/选填（requiredParams/optionalParams，其中的分组名按「前缀匹配」展开成具体带点键名）、
 * 默认值（default）、固定项（fixed/fixedValue）、取值范围（min/max）、允许取值（choices）、
 * 互斥（conflictsWith）、依赖（dependsOn）、类型（type）和日期格式（format）。</p>
 *
 * <p>解析规则：
 * <ol>
 *   <li>固定项：不管请求里传了什么，都按定义里的固定值写入解析结果；</li>
 *   <li>默认值：参数没有提供（null、空白字符串、空 Map、空 List 都算没提供）时，把定义里的默认值写入；</li>
 *   <li>必填：解析后仍为空就报 {@code MISSING_REQUIRED_PARAM}（固定项不报）；</li>
 *   <li>校验类型、日期格式、范围、允许取值、互斥、依赖，不通过报 {@code INVALID_PARAM}；</li>
 *   <li>请求里多出来的、定义里没有的参数原样保留，不算错误（兼容旧调用方）。</li>
 * </ol>
 * 所有错误信息都带上「模板名（任务名 + 子类型）」和「参数名」，一次收集多条错误，
 * 不会被第一条错误中断。</p>
 *
 * <p>task_sets 的参数里带点的键（如 {@code date_range.start_date}）对应请求体顶层同名嵌套对象；
 * 不带点的键（如 {@code limit}、{@code index_offset}）优先对应 {@code task_params} 里的同名键，
 * 也兼容写在请求体顶层（与预览原来的取值顺序一致）。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FetchParamDefinitionService {

    public static final String CODE_MISSING_REQUIRED_PARAM = "MISSING_REQUIRED_PARAM";
    public static final String CODE_INVALID_PARAM = "INVALID_PARAM";
    public static final String CODE_UNKNOWN_TASK = "UNKNOWN_TASK";

    private static final int DEFAULT_MAX_ERRORS = 200;

    private final FetchCatalogConfigLoader catalogLoader;

    // ==================== 对外入口：task 变体（tasks / fetch_info / task_set 展开后的叶子） ====================

    /**
     * 解析并校验单个 task 变体的参数。
     *
     * @param taskName   任务名（如 stock_daily）
     * @param taskSubType 任务子类型
     * @param rawParams  原始 task_params（可为 null）
     * @param scopePath  错误路径前缀（如 tasks[0]）
     * @param errors     错误收集列表
     * @return 合并固定值/默认值后的解析后参数（新 Map，不修改入参）；未知任务时返回原始参数副本
     */
    public Map<String, Object> resolveTaskParams(String taskName, int taskSubType,
                                                 Map<String, Object> rawParams,
                                                 String scopePath, List<FetchParamValidationError> errors) {
        TaskVariantConfig config = catalogLoader.findTaskVariant(taskName, taskSubType);
        if (config == null) {
            addError(errors, new FetchParamValidationError(
                    scopePath + ".task_name",
                    CODE_UNKNOWN_TASK,
                    "未知的任务类型: " + taskName + " (subType=" + taskSubType + ")"), DEFAULT_MAX_ERRORS);
            return deepCopyMap(rawParams);
        }
        return resolveTaskVariantWithConfig(taskName, taskSubType, config, rawParams, scopePath, errors, DEFAULT_MAX_ERRORS);
    }

    /**
     * 用已查到的 taskVariant 配置解析并校验参数（预览/创建/task_sets 叶子展开共用）。
     * 相同错误只记录一次，最多记录 maxErrors 条，避免几千个叶子任务把错误列表刷爆。
     */
    public Map<String, Object> resolveTaskVariantWithConfig(String taskName, int taskSubType,
                                                           TaskVariantConfig config,
                                                           Map<String, Object> rawParams,
                                                           String scopePath,
                                                           List<FetchParamValidationError> errors,
                                                           int maxErrors) {
        Map<String, Object> raw = rawParams == null ? new LinkedHashMap<>() : rawParams;
        Map<String, Object> working = deepCopyMap(raw);
        if (config == null) {
            return working;
        }
        String template = "模板 " + taskName + "(subType=" + taskSubType + ")";
        Map<String, ParamDef> defs = config.getParamDefs() != null ? config.getParamDefs() : Collections.emptyMap();

        if (raw.isEmpty() && !config.hasFlag("empty_params_allowed")) {
            addError(errors, new FetchParamValidationError(
                    scopePath,
                    CODE_INVALID_PARAM,
                    template + " 参数 task_params：不能为空"), maxErrors);
        }

        applyFixedAndDefaults(defs, working, (map, key) -> getPath(map, key), (map, key, value) -> setPath(map, key, value));

        // 必填检查
        List<String> requiredKeys = catalogLoader.resolveParamNames(defs, config.getRequiredParams());
        Set<String> checkedRequired = new HashSet<>();
        for (String req : requiredKeys) {
            if (req == null || !checkedRequired.add(req)) {
                continue;
            }
            ParamDef def = defs.get(req);
            if (def != null && def.isFixed()) {
                continue;
            }
            Object value = def != null ? getPath(working, req) : lookupFlatOrTopLevel(working, req);
            if (isEmptyValue(value)) {
                addError(errors, new FetchParamValidationError(
                        scopePath + "." + req,
                        CODE_MISSING_REQUIRED_PARAM,
                        template + " 参数 " + req + "：缺少必填参数"), maxErrors);
            }
        }

        validateDefinedValues(defs, working, (map, key) -> getPath(map, key), template, scopePath, errors, maxErrors, new HashSet<>());
        return working;
    }

    // ==================== 对外入口：task_sets 组参数 ====================

    /**
     * 对 task_sets 的一个任务组配置做参数合并（固定值/默认值写入工作副本）和校验。
     *
     * @return 合并后的请求对象副本（嵌套对象也是新副本，不修改入参）；结构性问题（缺 task_name 等）由调用方处理
     */
    public Map<String, Object> applyTaskSetDefaults(TaskSetVariantConfig config, String taskName,
                                                    Map<String, Object> rawTask,
                                                    String scopePath,
                                                    List<FetchParamValidationError> errors) {
        return applyTaskSetDefaults(config, taskName, rawTask, scopePath, errors, DEFAULT_MAX_ERRORS);
    }

    public Map<String, Object> applyTaskSetDefaults(TaskSetVariantConfig config, String taskName,
                                                    Map<String, Object> rawTask,
                                                    String scopePath,
                                                    List<FetchParamValidationError> errors,
                                                    int maxErrors) {
        Map<String, Object> raw = rawTask == null ? new LinkedHashMap<>() : rawTask;
        Map<String, Object> working = deepCopyMap(raw);
        if (config == null) {
            return working;
        }
        String template = "模板 " + taskName + "(taskSetSubType=" + config.getSubType() + ")";
        Map<String, ParamDef> defs = config.getParamDefs() != null ? config.getParamDefs() : Collections.emptyMap();

        applyFixedAndDefaults(defs, working, FetchParamDefinitionService::getTaskSetValue, FetchParamDefinitionService::setTaskSetValue);

        List<String> requiredKeys = catalogLoader.resolveParamNames(defs, config.getRequiredParams());
        Set<String> checkedRequired = new HashSet<>();
        for (String req : requiredKeys) {
            if (req == null || !checkedRequired.add(req)) {
                continue;
            }
            ParamDef def = defs.get(req);
            if (def != null && def.isFixed()) {
                continue;
            }
            Object value = getTaskSetValue(working, req);
            if (isEmptyValue(value)) {
                addError(errors, new FetchParamValidationError(
                        scopePath + "." + req,
                        CODE_MISSING_REQUIRED_PARAM,
                        template + " 参数 " + req + "：缺少必填参数"), maxErrors);
            }
        }

        validateDefinedValues(defs, working, FetchParamDefinitionService::getTaskSetValue, template, scopePath, errors, maxErrors, new HashSet<>());
        return working;
    }

    // ==================== 公共合并/校验逻辑 ====================

    private interface ValueAccessor {
        Object get(Map<String, Object> working, String key);
    }

    private interface ValueMutator {
        void set(Map<String, Object> working, String key, Object value);
    }

    private void applyFixedAndDefaults(Map<String, ParamDef> defs,
                                       Map<String, Object> working,
                                       ValueAccessor accessor,
                                       ValueMutator mutator) {
        // 1) 固定项：始终覆盖为固定值
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            ParamDef def = entry.getValue();
            if (def != null && def.isFixed()) {
                Object fixedValue = def.effectiveFixedValue();
                if (fixedValue != null) {
                    mutator.set(working, entry.getKey(), deepCopyValue(fixedValue));
                }
            }
        }
        // 2) 默认值：缺失时补上
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            ParamDef def = entry.getValue();
            if (def == null || def.isFixed()) {
                continue;
            }
            if (def.getDefaultValue() == null) {
                continue;
            }
            Object current = accessor.get(working, entry.getKey());
            if (isEmptyValue(current)) {
                mutator.set(working, entry.getKey(), deepCopyValue(def.getDefaultValue()));
            }
        }
    }

    private void validateDefinedValues(Map<String, ParamDef> defs,
                                       Map<String, Object> working,
                                       ValueAccessor accessor,
                                       String template,
                                       String scopePath,
                                       List<FetchParamValidationError> errors,
                                       int maxErrors,
                                       Set<String> conflictPairs) {
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            String key = entry.getKey();
            ParamDef def = entry.getValue();
            if (def == null) {
                continue;
            }
            Object value = accessor.get(working, key);
            if (isEmptyValue(value)) {
                continue;
            }
            validateSingleValue(defs, working, accessor, key, def, value, template, scopePath, errors, maxErrors, conflictPairs);
        }
    }

    private void validateSingleValue(Map<String, ParamDef> defs,
                                     Map<String, Object> working,
                                     ValueAccessor accessor,
                                     String key,
                                     ParamDef def,
                                     Object value,
                                     String template,
                                     String scopePath,
                                     List<FetchParamValidationError> errors,
                                     int maxErrors,
                                     Set<String> conflictPairs) {
        String path = scopePath + "." + key;
        String type = def.getType() == null ? null : def.getType().trim().toLowerCase(java.util.Locale.ROOT);
        boolean typeError = false;

        if ("number".equals(type)) {
            if (toBigDecimal(value) == null) {
                addError(errors, new FetchParamValidationError(
                        path, CODE_INVALID_PARAM,
                        template + " 参数 " + key + "：期望数字类型，当前值：" + describe(value)), maxErrors);
                typeError = true;
            }
        } else if ("boolean".equals(type)) {
            if (!isBooleanValue(value)) {
                addError(errors, new FetchParamValidationError(
                        path, CODE_INVALID_PARAM,
                        template + " 参数 " + key + "：期望布尔类型（true/false），当前值：" + describe(value)), maxErrors);
                typeError = true;
            }
        } else if ("string".equals(type)) {
            if (value instanceof Map<?, ?> || value instanceof List<?>) {
                addError(errors, new FetchParamValidationError(
                        path, CODE_INVALID_PARAM,
                        template + " 参数 " + key + "：期望字符串类型，当前值不是单个值"), maxErrors);
                typeError = true;
            }
        }

        // 日期格式校验
        String format = def.getFormat() == null ? null : def.getFormat().trim();
        if (!typeError && format != null && !format.isEmpty()) {
            String fmt = format.toLowerCase(java.util.Locale.ROOT);
            if ("yyyymmdd".equals(fmt)) {
                if (!isValidDate(String.valueOf(value).trim(), DateTimeFormatter.BASIC_ISO_DATE)) {
                    addError(errors, new FetchParamValidationError(
                            path, CODE_INVALID_PARAM,
                            template + " 参数 " + key + "：值 " + describe(value) + " 不符合日期格式 yyyyMMdd"), maxErrors);
                }
            } else if ("yyyy-mm-dd".equals(fmt)) {
                if (!isValidDate(String.valueOf(value).trim(), DateTimeFormatter.ISO_LOCAL_DATE)) {
                    addError(errors, new FetchParamValidationError(
                            path, CODE_INVALID_PARAM,
                            template + " 参数 " + key + "：值 " + describe(value) + " 不符合日期格式 yyyy-MM-dd"), maxErrors);
                }
            }
        }

        // 数值范围校验
        if (def.getMin() != null || def.getMax() != null) {
            BigDecimal number = toBigDecimal(value);
            if (number == null) {
                if (!typeError) {
                    addError(errors, new FetchParamValidationError(
                            path, CODE_INVALID_PARAM,
                            template + " 参数 " + key + "：值 " + describe(value) + " 不是数字，无法校验范围"), maxErrors);
                }
            } else {
                BigDecimal min = def.getMin() == null ? null : BigDecimal.valueOf(def.getMin());
                BigDecimal max = def.getMax() == null ? null : BigDecimal.valueOf(def.getMax());
                boolean tooSmall = min != null && number.compareTo(min) < 0;
                boolean tooLarge = max != null && number.compareTo(max) > 0;
                if (tooSmall || tooLarge) {
                    String range = (min != null ? min.stripTrailingZeros().toPlainString() : "-∞")
                            + " ~ " + (max != null ? max.stripTrailingZeros().toPlainString() : "+∞");
                    addError(errors, new FetchParamValidationError(
                            path, CODE_INVALID_PARAM,
                            template + " 参数 " + key + "：值 " + describe(value) + " 超出允许范围 [" + range + "]"), maxErrors);
                }
            }
        }

        // 允许取值校验
        List<Object> choices = def.getChoices();
        if (choices != null && !choices.isEmpty() && !matchesChoice(value, choices)) {
            addError(errors, new FetchParamValidationError(
                    path, CODE_INVALID_PARAM,
                    template + " 参数 " + key + "：值 " + describe(value) + " 不在允许取值 " + choices + " 中"), maxErrors);
        }

        // 互斥校验
        if (def.getConflictsWith() != null) {
            for (String otherRef : def.getConflictsWith()) {
                if (otherRef == null || otherRef.isBlank()) {
                    continue;
                }
                List<String> resolved = catalogLoader.resolveParamNames(defs, Collections.singletonList(otherRef));
                for (String otherKey : resolved) {
                    if (otherKey == null || otherKey.equals(key)) {
                        continue;
                    }
                    Object otherValue = accessor.get(working, otherKey);
                    if (!isEmptyValue(otherValue)) {
                        String pairKey = key.compareTo(otherKey) <= 0 ? key + "\u0000" + otherKey : otherKey + "\u0000" + key;
                        if (conflictPairs.add(pairKey)) {
                            addError(errors, new FetchParamValidationError(
                                    path, CODE_INVALID_PARAM,
                                    template + " 参数 " + key + " 与 " + otherKey + " 互斥，不能同时提供"), maxErrors);
                        }
                    }
                }
            }
        }

        // 依赖校验：本参数非空时，dependsOn 里列出的每个参数都必须有值
        if (def.getDependsOn() != null) {
            for (String depRef : def.getDependsOn()) {
                if (depRef == null || depRef.isBlank()) {
                    continue;
                }
                List<String> resolved = catalogLoader.resolveParamNames(defs, Collections.singletonList(depRef));
                boolean satisfied;
                if (resolved.size() == 1 && resolved.get(0).equals(depRef)) {
                    // 精确键引用（或无法展开的悬空引用）：要求这个键本身非空
                    satisfied = !isEmptyValue(accessor.get(working, depRef));
                } else {
                    // 分组前缀引用：展开后的任一具体键有值即认为提供了该依赖
                    satisfied = false;
                    for (String concrete : resolved) {
                        if (!isEmptyValue(accessor.get(working, concrete))) {
                            satisfied = true;
                            break;
                        }
                    }
                }
                if (!satisfied) {
                    addError(errors, new FetchParamValidationError(
                            path, CODE_INVALID_PARAM,
                            template + " 参数 " + key + " 依赖 " + depRef + "，但 " + depRef + " 未提供"), maxErrors);
                }
            }
        }
    }

    // ==================== task_sets 取值/写值 ====================

    /**
     * task_sets 取值：带点键走请求体顶层嵌套路径；不带点键先看 task_params，再看顶层。
     */
    @SuppressWarnings("unchecked")
    static Object getTaskSetValue(Map<String, Object> working, String key) {
        if (key == null) {
            return null;
        }
        if (key.contains(".")) {
            return getPath(working, key);
        }
        Object tp = working.get("task_params");
        if (tp instanceof Map<?, ?> tpMap) {
            Object v = tpMap.get(key);
            if (!isEmptyValue(v)) {
                return v;
            }
        }
        Object top = working.get(key);
        if (!isEmptyValue(top)) {
            return top;
        }
        return tp instanceof Map<?, ?> tpMap2 ? tpMap2.get(key) : null;
    }

    /**
     * task_sets 写值：带点键写到请求体顶层嵌套路径；不带点键优先写进 task_params（不存在时写顶层）。
     */
    @SuppressWarnings("unchecked")
    static void setTaskSetValue(Map<String, Object> working, String key, Object value) {
        if (key == null) {
            return;
        }
        if (key.contains(".")) {
            setPath(working, key, value);
            return;
        }
        Object tp = working.get("task_params");
        if (tp instanceof Map<?, ?> tpMap) {
            ((Map<String, Object>) tpMap).put(key, value);
        } else {
            working.put(key, value);
        }
    }

    /** 兼容旧逻辑：不带点键先查 task_params（非空），再查顶层。 */
    @SuppressWarnings("unchecked")
    private static Object lookupFlatOrTopLevel(Map<String, Object> working, String key) {
        if (key == null) {
            return null;
        }
        Object tp = working.get("task_params");
        if (tp instanceof Map<?, ?> tpMap) {
            Object v = tpMap.get(key);
            if (!isEmptyValue(v)) {
                return v;
            }
        }
        return working.get(key);
    }

    // ==================== 通用小工具 ====================

    @SuppressWarnings("unchecked")
    static Object getPath(Map<String, Object> map, String dottedKey) {
        if (map == null || dottedKey == null) {
            return null;
        }
        if (!dottedKey.contains(".")) {
            return map.get(dottedKey);
        }
        String[] parts = dottedKey.split("\\.");
        Object current = map;
        for (String part : parts) {
            if (!(current instanceof Map<?, ?> m)) {
                return null;
            }
            current = m.get(part);
        }
        return current;
    }

    @SuppressWarnings("unchecked")
    static void setPath(Map<String, Object> map, String dottedKey, Object value) {
        if (map == null || dottedKey == null) {
            return;
        }
        if (!dottedKey.contains(".")) {
            map.put(dottedKey, value);
            return;
        }
        String[] parts = dottedKey.split("\\.");
        Map<String, Object> current = map;
        for (int i = 0; i < parts.length - 1; i++) {
            String part = parts[i];
            Object next = current.get(part);
            if (!(next instanceof Map<?, ?>)) {
                Map<String, Object> created = new LinkedHashMap<>();
                current.put(part, created);
                current = created;
            } else {
                current = (Map<String, Object>) next;
            }
        }
        current.put(parts[parts.length - 1], value);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (source == null) {
            return copy;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    public static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                copy.put(String.valueOf(e.getKey()), deepCopyValue(e.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopyValue(item));
            }
            return copy;
        }
        return value;
    }

    static boolean isEmptyValue(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof String s) {
            return s.isBlank();
        }
        if (value instanceof Map<?, ?> m) {
            if (m.isEmpty()) {
                return true;
            }
            for (Object v : m.values()) {
                if (!isEmptyValue(v)) {
                    return false;
                }
            }
            return true;
        }
        if (value instanceof List<?> l) {
            return l.isEmpty();
        }
        return false;
    }

    static BigDecimal toBigDecimal(Object value) {
        if (value == null) {
            return null;
        }
        try {
            if (value instanceof BigDecimal bd) {
                return bd;
            }
            if (value instanceof Number n) {
                if (n instanceof Double d && (d.isNaN() || d.isInfinite())) {
                    return null;
                }
                if (n instanceof Float f && (f.isNaN() || f.isInfinite())) {
                    return null;
                }
                return new BigDecimal(n.toString());
            }
            if (value instanceof String s) {
                String trimmed = s.trim();
                if (trimmed.isEmpty()) {
                    return null;
                }
                if (!trimmed.matches("[-+]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][-+]?\\d+)?")) {
                    return null;
                }
                return new BigDecimal(trimmed);
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private static boolean isBooleanValue(Object value) {
        if (value instanceof Boolean) {
            return true;
        }
        if (value instanceof String s) {
            String t = s.trim();
            return "true".equalsIgnoreCase(t) || "false".equalsIgnoreCase(t);
        }
        return false;
    }

    private static boolean isValidDate(String text, DateTimeFormatter formatter) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        try {
            LocalDate.parse(text, formatter);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean matchesChoice(Object value, List<Object> choices) {
        BigDecimal valueNumber = toBigDecimal(value);
        for (Object choice : choices) {
            if (choice == null) {
                if (value == null) {
                    return true;
                }
                continue;
            }
            BigDecimal choiceNumber = toBigDecimal(choice);
            if (valueNumber != null && choiceNumber != null) {
                if (valueNumber.compareTo(choiceNumber) == 0) {
                    return true;
                }
            } else if (String.valueOf(value).equals(String.valueOf(choice))) {
                return true;
            }
        }
        return false;
    }

    private static String describe(Object value) {
        if (value instanceof Map<?, ?>) {
            return "对象";
        }
        if (value instanceof List<?>) {
            return "数组";
        }
        String s = String.valueOf(value);
        return s.length() > 80 ? s.substring(0, 80) + "..." : s;
    }

    private static void addError(List<FetchParamValidationError> errors, FetchParamValidationError error, int maxErrors) {
        if (errors == null) {
            return;
        }
        if (errors.size() >= maxErrors) {
            return;
        }
        if (!errors.contains(error)) {
            errors.add(error);
        }
    }
}
