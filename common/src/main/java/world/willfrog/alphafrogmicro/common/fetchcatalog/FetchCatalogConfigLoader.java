package world.willfrog.alphafrogmicro.common.fetchcatalog;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Admin Fetch 任务 Catalog JSON 配置加载器。
 * <p>
 * 在 Spring 容器启动时通过 {@code @PostConstruct} 自动从 classpath 加载
 * {@code fetch-catalog/catalog-index.json} 索引文件及其引用的所有数据类型配置。
 * 加载完成后对外提供按 dataType / subType 查询配置的能力，以及
 * {@link #resolveParamNames(String, Collection)}、{@link #resolveRequiredOptional} 等参数名解析辅助方法。
 * </p>
 * <p>
 * <b>Fail-Fast 策略</b>：如果索引文件加载失败或最终没有任何有效配置被加载，
 * 将抛出运行时异常阻止应用启动，避免下游服务在运行时因缺少配置而产生难以排查的 NPE。
 * </p>
 * <p>
 * <b>参数定义校验口径（负责人 2026-12-19 裁定）</b>：
 * <ul>
 *   <li><b>唯一阻止服务启动的阻塞项（blocking）</b>：同一参数 {@code fixed=true} 又出现在
 *       {@code requiredParams}（{@code requiredParams} 先按分组名规则展开、去重后判断）。
 *       严格模式下抛出 {@link FetchCatalogValidationException}（{@link IllegalStateException} 子类），
 *       并由 {@link #load()} 向上抛出阻止启动。</li>
 *   <li><b>其余所有定义问题只记警告（log.warn）、不抛异常、不阻止启动</b>：
 *       subType 重复、{@code outputTaskVariantSubType} 悬空、required/optional 交集（展开后必填优先、
 *       从选填移除）、min 大于 max、fixed 值/default 约束不满足、{@code fixed=true} 出现在
 *       {@code optionalParams}、conflictsWith/dependsOn 引用自身/不存在/有歧义、
 *       required/optional 悬空引用、{@code expandParam} 为空或找不到定义等。</li>
 *   <li><b>单个目录文件读取失败</b>（缺失/JSON 写错）保持现有行为：记 error 日志并继续加载其余文件
 *       （只统计 failedCount），不阻止启动。</li>
 * </ul>
 * 严格开关为 {@link #STRICT_VALIDATION}（默认 true，对应负责人裁定）；若改为 false，
 * blocking 问题也只打印 warn 日志不抛异常。
 * </p>
 *
 * @see FetchCatalogIndex
 * @see FetchDataTypeConfig
 * @see FetchCatalogValidationException
 */
@Component
@Slf4j
public class FetchCatalogConfigLoader {

    private static final String CATALOG_INDEX_PATH = "fetch-catalog/catalog-index.json";

    /**
     * 严格校验开关：默认 true。
     * <p>负责人 2026-12-19 裁定：仅「同一参数 fixed=true 又出现在 requiredParams」这类坏定义阻止服务启动，
     * 其余问题只告警。本开关为 true 时 {@link #validateConfig(String, FetchDataTypeConfig)} 对 blocking
     * 问题抛出 {@link FetchCatalogValidationException}；若改为 false，blocking 问题也只打印 warn 日志。</p>
     */
    private static final boolean STRICT_VALIDATION = true;

    private static final String TEMPLATE_KIND_TASK = "task";
    private static final String TEMPLATE_KIND_SET = "set";

    /** 显式关闭未知属性报错，提高 JSON 配置的前向兼容性 */
    private final ObjectMapper objectMapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 使用 LinkedHashMap 保持加载顺序，便于前端列表展示时顺序可预期 */
    private final Map<String, FetchDataTypeConfig> configMap = new LinkedHashMap<>();

    /** 自定义配置根目录（供测试使用）；为 null 时从 classpath 读取 */
    private final Path baseDir;

    /**
     * Spring 使用的无参构造器：从 classpath 读取 {@code fetch-catalog/} 下的配置。
     */
    public FetchCatalogConfigLoader() {
        this(null);
    }

    /**
     * 指定配置根目录的构造器（包级可见，主要供测试在临时目录中构造小规模目录）。
     *
     * @param baseDir 配置根目录；为 null 时等同于无参构造器（从 classpath 读取）
     */
    FetchCatalogConfigLoader(Path baseDir) {
        this.baseDir = baseDir;
    }

    /**
     * 应用启动时自动加载所有 Fetch Catalog 配置。
     * <p>
     * 加载流程：<br>
     * 1. 清空上次加载结果（支持重复调用）<br>
     * 2. 读取 catalog-index.json 索引文件<br>
     * 3. 遍历索引中声明的 dataType 条目，逐个加载对应 JSON 配置<br>
     * 4. 对每个 dataType 做参数定义校验（{@link #validateConfig(String, FetchDataTypeConfig)}）：
     *    只有 blocking 问题（fixed=true 又出现在 requiredParams）在严格模式下抛出异常阻止启动，
     *    其余问题逐条打印 warn 日志<br>
     * 5. 如果最终 configMap 为空，抛出异常阻止启动
     * </p>
     * <p>
     * 负责人 2026-12-19 裁定：只有 fixed 与 requiredParams 同时出现（blocking）阻止启动；
     * 单文件读取失败仍记日志继续；其余定义问题只告警。
     * </p>
     *
     * @throws FetchCatalogValidationException 严格模式下存在 blocking 坏定义（fixed=true 又在 requiredParams）
     * @throws RuntimeException                当索引文件不可读或 configMap 为空时
     */
    @PostConstruct
    public void load() {
        log.info("Loading fetch catalog configurations from {}...",
                baseDir != null ? baseDir : "classpath");
        configMap.clear();
        try {
            FetchCatalogIndex index = readJson(CATALOG_INDEX_PATH, FetchCatalogIndex.class);
            if (index == null || index.getDataTypes() == null) {
                throw new IllegalStateException("Catalog index is empty or missing dataTypes");
            }
            if (index.getVersion() != null) {
                log.info("Loading fetch catalog index version: {}", index.getVersion());
            }

            int failedCount = 0;
            for (FetchCatalogIndex.DataTypeEntry entry : index.getDataTypes()) {
                String name = entry.getName();
                String filePath = entry.getFile();
                try {
                    FetchDataTypeConfig config = readJson(filePath, FetchDataTypeConfig.class);
                    if (config != null) {
                        validateConfig(name, config);
                        configMap.put(name, config);
                        log.info("Loaded fetch catalog for dataType={}, taskVariants={}, taskSetVariants={}",
                                name,
                                config.getTaskVariants() != null ? config.getTaskVariants().size() : 0,
                                config.getTaskSetVariants() != null ? config.getTaskSetVariants().size() : 0);
                    } else {
                        failedCount++;
                        log.error("Failed to load fetch catalog config for {}: file {} returned null", name, filePath);
                    }
                } catch (FetchCatalogValidationException e) {
                    // 负责人 2026-12-19 裁定：只有 blocking 坏定义（fixed=true 又出现在 requiredParams）
                    // 抛出 FetchCatalogValidationException 阻止服务启动，必须向上抛出、不能被下面的通用 catch 吞掉。
                    throw e;
                } catch (Exception e) {
                    // 保持现有单文件读取失败行为：记 error 日志、failedCount++，继续加载其余文件。
                    failedCount++;
                    log.error("Failed to load fetch catalog config for {} from {}", name, filePath, e);
                }
            }

            if (configMap.isEmpty()) {
                throw new IllegalStateException("No fetch catalog configurations loaded. Application cannot start.");
            }
            log.info("Fetch catalog loading completed. Loaded: {}, Failed: {}", configMap.size(), failedCount);
            log.info("Fetch catalog data types: {}", configMap.keySet());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to load fetch catalog configurations from " + CATALOG_INDEX_PATH, e);
        }
    }

    // ==================== 参数名解析辅助方法 ====================

    /**
     * 把参数引用名解析为指定模板 {@code paramDefs} 中的具体键名（单名解析规则）。
     * <p>对每个 name 的解析规则：</p>
     * <ul>
     *   <li>若 name 是 {@code paramDefs} 的精确键 → 保留 name 本身（精确键优先，即使同时存在
     *       {@code name + "."} 前缀的带点键也不展开）；</li>
     *   <li>否则若 {@code paramDefs} 有键以 {@code name + "."} 开头 → 按 {@code paramDefs} 迭代顺序
     *       展开为这些带点键（例如分组名 {@code date_range} 展开为
     *       {@code date_range.start_date}、{@code date_range.end_date}）；只认「名字 + 点」开头，
     *       {@code trade_dates} 不会匹配 {@code trade_dates2}；</li>
     *   <li>否则原样保留 name（用于后续校验告警）。
     *       分组下面没有任何带点键时不展开，名字原样保留。</li>
     * </ul>
     *
     * <p>{@code templateKey} 支持的格式（字符串中的分隔符可以用 {@code #} 或 {@code :}）：</p>
     * <ul>
     *   <li>{@code <dataType>#task:<subType>} / {@code <dataType>#set:<subType>}：
     *       分别查找 taskVariant / taskSetVariant；</li>
     *   <li>{@code <dataType>:task:<subType>} / {@code <dataType>:set:<subType>}：
     *       与上面同义的 {@code :} 分隔写法；</li>
     *   <li>{@code <dataType>#<subType>} / {@code <dataType>:<subType>}：
     *       先查 taskVariant，找不到再查 taskSetVariant；</li>
     *   <li>纯 {@code <dataType>}：仅当该 dataType 在目录中恰好只有一个变体
     *       （taskVariants 与 taskSetVariants 合计 1 个）时使用它；有多个变体时无法确定该用哪个，
     *       按原样返回 names。</li>
     * </ul>
     * <p>注意：dataType 本身包含 {@code :} 时请用 {@code #} 作为分隔符，避免解析歧义。
     * templateKey 为空/空白、格式不认识、dataType 或变体找不到时均不抛异常，
     * 直接原样返回 names（names 为 null 时返回空列表）。</p>
     *
     * @param templateKey 模板标识，格式见上
     * @param names       原始参数引用名集合；为 null 时返回空列表
     * @return 解析后的参数键名列表（新列表，不修改入参）
     */
    public List<String> resolveParamNames(String templateKey, Collection<String> names) {
        List<String> original = names == null ? new ArrayList<>() : new ArrayList<>(names);
        if (templateKey == null || templateKey.isBlank()) {
            return original;
        }
        String key = templateKey.trim();
        Map<String, ParamDef> paramDefs = findParamDefsByTemplateKey(key);
        if (paramDefs == null) {
            return original;
        }
        return resolveParamNames(paramDefs, original);
    }

    /**
     * 把参数引用名解析为给定 {@code paramDefs} 中的具体键名（单名解析核心逻辑）。
     * <p>规则与 {@link #resolveParamNames(String, Collection)} 相同：精确键优先保留；
     * 否则按 {@code paramDefs} 迭代顺序展开以 {@code name + "."} 开头的键；否则原样保留。
     * 供手里已有 {@code paramDefs} 的调用方直接使用。</p>
     *
     * @param paramDefs 参数定义映射；为 null 时视为空映射（所有 name 原样保留）
     * @param names     原始参数引用名集合；为 null 时返回空列表
     * @return 解析后的参数键名列表（新列表，不修改入参）
     */
    public List<String> resolveParamNames(Map<String, ParamDef> paramDefs, Collection<String> names) {
        List<String> result = new ArrayList<>();
        if (names == null) {
            return result;
        }
        Map<String, ParamDef> defs = paramDefs != null ? paramDefs : Collections.emptyMap();
        for (String name : names) {
            if (name == null || defs.containsKey(name)) {
                result.add(name);
                continue;
            }
            String prefix = name + ".";
            List<String> expanded = new ArrayList<>();
            for (String defKey : defs.keySet()) {
                if (defKey != null && defKey.startsWith(prefix)) {
                    expanded.add(defKey);
                }
            }
            if (!expanded.isEmpty()) {
                result.addAll(expanded);
            } else {
                result.add(name);
            }
        }
        return result;
    }

    /**
     * 对 requiredParams / optionalParams 做分组名展开、合并去重与「必填优先」清理（校验专用辅助方法）。
     * <p>规则：</p>
     * <ol>
     *   <li>对每个原始名字按 {@link #resolveParamNames(Map, Collection)} 单名规则解析：
     *       精确键 → 自身；否则 {@code name + "."} 前缀键按 paramDefs 迭代顺序展开；
     *       否则原样保留；</li>
     *   <li>同一列表内重复展开到的键合并去重（保留首次出现的顺序）；</li>
     *   <li>展开后同一个键同时落在 required 与 optional 时，<b>以必填为准</b>：该键保留在 required，
     *       从 optional 移除，并记录在 {@link ResolvedParamLists#getRemovedFromOptional()} 中供告警输出；</li>
     *   <li>原始列表里直接重复出现的名字（raw required 与 raw optional 都出现）记录在
     *       {@link ResolvedParamLists#getRawIntersection()}；由这些原始交集名展开出的键视为已被原始交集
     *       告警覆盖，记录在 {@link ResolvedParamLists#getRemovedFromOptionalNotCovered()} 之外的集合中，
     *       避免重复告警。</li>
     * </ol>
     * <p>该辅助方法不产生任何日志或异常，只返回结构化的解析结果；校验逻辑用它生成警告和 blocking 问题，
     * 测试也可以直接调用它验证分组规则（a/b/c 边界）。</p>
     *
     * @param paramDefs     参数定义映射；为 null 时视为空映射
     * @param requiredParams 原始 requiredParams 列表；为 null 时视为空列表
     * @param optionalParams 原始 optionalParams 列表；为 null 时视为空列表
     * @return 结构化解析结果（required/optional/rawIntersection/removed 列表与各键的原始引用名来源）
     */
    public ResolvedParamLists resolveRequiredOptional(Map<String, ParamDef> paramDefs,
                                                      List<String> requiredParams,
                                                      List<String> optionalParams) {
        Map<String, ParamDef> defs = paramDefs != null ? paramDefs : Collections.emptyMap();
        List<String> required = requiredParams != null ? requiredParams : Collections.emptyList();
        List<String> optional = optionalParams != null ? optionalParams : Collections.emptyList();

        Map<String, List<String>> requiredOrigins = expandWithOrigins(defs, required);
        Map<String, List<String>> optionalOrigins = expandWithOrigins(defs, optional);

        // 原始列表交集（名字原样同时出现在 required 与 optional）
        List<String> rawIntersection = new ArrayList<>();
        Set<String> optionalRawSet = new LinkedHashSet<>(optional);
        Set<String> seenRaw = new HashSet<>();
        for (String raw : required) {
            if (optionalRawSet.contains(raw) && seenRaw.add(raw)) {
                rawIntersection.add(raw);
            }
        }
        // 原始交集名展开后的键：这些键已由原始交集警告覆盖，不再重复报「展开后交集」
        Set<String> coveredByRawIntersection = new HashSet<>();
        for (String raw : rawIntersection) {
            coveredByRawIntersection.addAll(resolveParamNames(defs, Collections.singletonList(raw)));
        }

        List<String> resolvedRequired = new ArrayList<>(requiredOrigins.keySet());
        Set<String> requiredSet = new HashSet<>(resolvedRequired);
        List<String> resolvedOptional = new ArrayList<>();
        List<String> removedFromOptional = new ArrayList<>();
        List<String> removedFromOptionalNotCovered = new ArrayList<>();
        for (String key : optionalOrigins.keySet()) {
            if (requiredSet.contains(key)) {
                // 展开后同一个键同时在必填和选填：以必填为准，从选填移除
                removedFromOptional.add(key);
                if (!coveredByRawIntersection.contains(key)) {
                    removedFromOptionalNotCovered.add(key);
                }
            } else {
                resolvedOptional.add(key);
            }
        }
        return new ResolvedParamLists(resolvedRequired, resolvedOptional, rawIntersection,
                removedFromOptional, removedFromOptionalNotCovered, requiredOrigins, optionalOrigins);
    }

    /**
     * requiredParams / optionalParams 展开、去重、必填优先清理后的结构化结果。
     *
     * @see FetchCatalogConfigLoader#resolveRequiredOptional(Map, List, List)
     */
    public static final class ResolvedParamLists {

        private final List<String> required;
        private final List<String> optional;
        private final List<String> rawIntersection;
        private final List<String> removedFromOptional;
        private final List<String> removedFromOptionalNotCovered;
        private final Map<String, List<String>> requiredOrigins;
        private final Map<String, List<String>> optionalOrigins;

        private ResolvedParamLists(List<String> required,
                                   List<String> optional,
                                   List<String> rawIntersection,
                                   List<String> removedFromOptional,
                                   List<String> removedFromOptionalNotCovered,
                                   Map<String, List<String>> requiredOrigins,
                                   Map<String, List<String>> optionalOrigins) {
            this.required = Collections.unmodifiableList(new ArrayList<>(required));
            this.optional = Collections.unmodifiableList(new ArrayList<>(optional));
            this.rawIntersection = Collections.unmodifiableList(new ArrayList<>(rawIntersection));
            this.removedFromOptional = Collections.unmodifiableList(new ArrayList<>(removedFromOptional));
            this.removedFromOptionalNotCovered =
                    Collections.unmodifiableList(new ArrayList<>(removedFromOptionalNotCovered));
            this.requiredOrigins = immutableOrigins(requiredOrigins);
            this.optionalOrigins = immutableOrigins(optionalOrigins);
        }

        private static Map<String, List<String>> immutableOrigins(Map<String, List<String>> origins) {
            Map<String, List<String>> copy = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> entry : origins.entrySet()) {
                copy.put(entry.getKey(), Collections.unmodifiableList(new ArrayList<>(entry.getValue())));
            }
            return Collections.unmodifiableMap(copy);
        }

        /** 展开、去重后的必填参数键列表（保持 paramDefs 迭代/原始列表顺序） */
        public List<String> getRequired() {
            return required;
        }

        /** 展开、去重并移除与必填重叠项后的选填参数键列表 */
        public List<String> getOptional() {
            return optional;
        }

        /** 原始 requiredParams 与 optionalParams 中名字原样相同的交集（按 required 顺序、去重） */
        public List<String> getRawIntersection() {
            return rawIntersection;
        }

        /** 因与 required 重叠而从 optional 移除的全部键（展开去重后） */
        public List<String> getRemovedFromOptional() {
            return removedFromOptional;
        }

        /** 因与 required 重叠而从 optional 移除、且未被原始交集警告覆盖的键（用于输出去重后的告警） */
        public List<String> getRemovedFromOptionalNotCovered() {
            return removedFromOptionalNotCovered;
        }

        /** 必填展开后每个键的来源原始引用名列表（key -> raw required names，按出现顺序去重） */
        public Map<String, List<String>> getRequiredOrigins() {
            return requiredOrigins;
        }

        /** 选填展开后每个键的来源原始引用名列表（key -> raw optional names，按出现顺序去重；含被移除的键） */
        public Map<String, List<String>> getOptionalOrigins() {
            return optionalOrigins;
        }
    }

    /**
     * 把一组原始引用名按 {@link #resolveParamNames(Map, Collection)} 展开为
     * 「展开后键 -> 来源原始名列表（按出现顺序去重）」的有序映射。
     */
    private Map<String, List<String>> expandWithOrigins(Map<String, ParamDef> defs, List<String> names) {
        Map<String, LinkedHashSet<String>> origins = new LinkedHashMap<>();
        for (String raw : names) {
            List<String> resolved = resolveParamNames(defs, Collections.singletonList(raw));
            for (String key : resolved) {
                origins.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(raw);
            }
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> entry : origins.entrySet()) {
            result.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
        return result;
    }

    /**
     * 按 templateKey 字符串查找对应的 paramDefs；找不到、格式不认识或无法确定唯一变体时返回 null。
     */
    private Map<String, ParamDef> findParamDefsByTemplateKey(String templateKey) {
        int hashIdx = templateKey.indexOf('#');
        int colonIdx = templateKey.indexOf(':');
        if (hashIdx < 0 && colonIdx < 0) {
            // 纯 dataType：仅当恰好只有一个变体时才能确定 paramDefs
            return findSingleVariantParamDefs(templateKey);
        }
        int sepIdx = hashIdx >= 0 ? hashIdx : colonIdx;

        String dataType = templateKey.substring(0, sepIdx);
        String rest = templateKey.substring(sepIdx + 1);
        String kind = null;
        String subTypeText = rest;
        String taskPrefix = TEMPLATE_KIND_TASK + ":";
        String setPrefix = TEMPLATE_KIND_SET + ":";
        if (rest.startsWith(taskPrefix)) {
            kind = TEMPLATE_KIND_TASK;
            subTypeText = rest.substring(taskPrefix.length());
        } else if (rest.startsWith(setPrefix)) {
            kind = TEMPLATE_KIND_SET;
            subTypeText = rest.substring(setPrefix.length());
        }

        int subType;
        try {
            subType = Integer.parseInt(subTypeText.trim());
        } catch (NumberFormatException e) {
            return null;
        }

        FetchDataTypeConfig config = configMap.get(dataType);
        if (config == null) {
            return null;
        }
        if (TEMPLATE_KIND_TASK.equals(kind)) {
            TaskVariantConfig tv = config.findTaskVariant(subType);
            return tv != null ? tv.getParamDefs() : null;
        }
        if (TEMPLATE_KIND_SET.equals(kind)) {
            TaskSetVariantConfig tsv = config.findTaskSetVariant(subType);
            return tsv != null ? tsv.getParamDefs() : null;
        }
        // 未显式指定 task/set：先查 taskVariant，找不到再查 taskSetVariant
        TaskVariantConfig tv = config.findTaskVariant(subType);
        if (tv != null) {
            return tv.getParamDefs();
        }
        TaskSetVariantConfig tsv = config.findTaskSetVariant(subType);
        return tsv != null ? tsv.getParamDefs() : null;
    }

    /**
     * 纯 dataType（不带 subType）时：仅当 taskVariants + taskSetVariants 合计恰好 1 个变体时返回其 paramDefs。
     */
    private Map<String, ParamDef> findSingleVariantParamDefs(String dataType) {
        FetchDataTypeConfig config = configMap.get(dataType);
        if (config == null) {
            return null;
        }
        List<TaskVariantConfig> taskVariants = config.getTaskVariants();
        List<TaskSetVariantConfig> taskSetVariants = config.getTaskSetVariants();
        int taskCount = taskVariants == null ? 0 : taskVariants.size();
        int setCount = taskSetVariants == null ? 0 : taskSetVariants.size();
        if (taskCount + setCount != 1) {
            return null;
        }
        if (taskCount == 1) {
            TaskVariantConfig tv = taskVariants.get(0);
            return tv != null ? tv.getParamDefs() : null;
        }
        TaskSetVariantConfig tsv = taskSetVariants.get(0);
        return tsv != null ? tsv.getParamDefs() : null;
    }

    // ==================== 参数定义校验（blocking + warnings） ====================

    /**
     * 收集一个数据类型配置的阻塞问题（blocking）。唯一阻塞项是：参数 {@code fixed=true} 又出现在
     * {@code requiredParams}（requiredParams 先按分组名规则展开、合并去重后判断）。
     * <p>负责人 2026-12-19 裁定：只有这一类坏定义会阻止服务启动；其余问题见
     * {@link #collectValidationWarnings(String, FetchDataTypeConfig)}。</p>
     * <p>消息格式示例：{@code [dataType=adj_factor taskVariant subType=1] 参数 ts_code 定义矛盾：fixed 与 requiredParams 同时出现}；
     * 分组展开路径会同时给出带点键和原始引用名，例如
     * {@code 参数 trade_dates.start_date（由 requiredParams 中的 trade_dates 展开）定义矛盾：fixed 与 requiredParams 同时出现}。</p>
     *
     * @param dataType 数据类型名；为 null 时回退用 {@code config.getDataType()}
     * @param config   数据类型配置；为 null 时返回空列表
     * @return blocking 问题消息列表（按检查顺序）
     */
    public List<String> collectBlockingIssues(String dataType, FetchDataTypeConfig config) {
        return new ArrayList<>(computeValidation(dataType, config).blocking);
    }

    /**
     * 收集一个数据类型配置的全部告警（warnings）。负责人 2026-12-19 裁定：除 blocking 项
     * （fixed=true 又在 requiredParams，见 {@link #collectBlockingIssues}）以外的所有定义问题都只告警：
     * <ol>
     *   <li>taskVariant / taskSetVariant 的 subType 重复；</li>
     *   <li>taskSetVariant 的 {@code outputTaskVariantSubType} 未指向本文件内存在的 taskVariant；</li>
     *   <li>requiredParams 与 optionalParams 交集（原始交集 + 分组展开后交集；展开后以必填为准，
     *       从 optionalParams 移除重叠项并告警）；</li>
     *   <li>{@code fixed=true} 出现在 optionalParams；</li>
     *   <li>{@code min > max}；</li>
     *   <li>{@code fixed=true} 时固定值（{@code fixedValue} 优先，否则 {@code default}）为空、
     *       不在 choices、非数字无法与 min/max 比较、或小于 min / 大于 max；</li>
     *   <li>默认值：不在 choices、非数字无法与 min/max 比较、或小于 min / 大于 max；</li>
     *   <li>{@code conflictsWith} / {@code dependsOn} 引用空/空白、引用自身、前缀展开多键有歧义、悬空不存在；</li>
     *   <li>requiredParams / optionalParams 展开后悬空引用；taskSetVariant 的 {@code expandParam}
     *       为空/空白或既非精确键也无 {@code expandParam + "."} 前缀分组键（不要求 expandParam 出现在
     *       required/optional 列表中，也不按分组名展开它）。</li>
     * </ol>
     * <p>消息统一前缀为 {@code [dataType=<dataType> taskVariant subType=<n>] } 或
     * {@code [dataType=<dataType> taskSetVariant subType=<n>] }，消息内容包含参数名和矛盾标记。</p>
     *
     * @param dataType 数据类型名；为 null 时回退用 {@code config.getDataType()}
     * @param config   数据类型配置；为 null 时返回空列表
     * @return 告警消息列表（按检查顺序）
     */
    public List<String> collectValidationWarnings(String dataType, FetchDataTypeConfig config) {
        return new ArrayList<>(computeValidation(dataType, config).warnings);
    }

    /**
     * 按检查项 1-9 顺序返回全部消息（blocking 与 warnings 合并，保持检查顺序；不短路）。
     * <p>这是保留的旧签名：其中 blocking 消息（fixed 与 requiredParams 同时出现）在严格模式下会阻止启动，
     * 其余消息只是告警。若只需要区分两类问题，请分别调用
     * {@link #collectBlockingIssues(String, FetchDataTypeConfig)} 与
     * {@link #collectValidationWarnings(String, FetchDataTypeConfig)}。</p>
     *
     * @param dataType 数据类型名；为 null 时回退用 {@code config.getDataType()}
     * @param config   数据类型配置；为 null 时返回空列表
     * @return 全部问题消息（按检查顺序，blocking 与 warnings 合并）
     */
    public List<String> collectValidationIssues(String dataType, FetchDataTypeConfig config) {
        return new ArrayList<>(computeValidation(dataType, config).all);
    }

    /**
     * 校验单个数据类型配置（供 {@link #load()} 调用）。
     * <p>负责人 2026-12-19 裁定：只有 blocking 问题（fixed=true 又出现在 requiredParams）在严格模式下
     * 抛出 {@link FetchCatalogValidationException} 阻止启动；其余问题逐条 {@code log.warn} 不抛异常。
     * 告警先逐条打印，再检查 blocking，保证抛异常时告警也已输出。</p>
     *
     * @param dataType 数据类型名
     * @param config   数据类型配置
     * @throws FetchCatalogValidationException 严格模式且存在 blocking 坏定义
     */
    void validateConfig(String dataType, FetchDataTypeConfig config) {
        ValidationResult result = computeValidation(dataType, config);
        for (String warning : result.warnings) {
            log.warn("{}", warning);
        }
        if (!result.blocking.isEmpty()) {
            if (STRICT_VALIDATION) {
                throw new FetchCatalogValidationException(String.join("; ", result.blocking));
            }
            for (String blocking : result.blocking) {
                log.warn("{}", blocking);
            }
        }
    }

    /**
     * 收集结果内部结构：all（按检查顺序的全部消息）、blocking（阻塞项）、warnings（告警项）。
     */
    private static final class ValidationResult {
        private final List<String> all = new ArrayList<>();
        private final List<String> blocking = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();

        private void blocking(String message) {
            all.add(message);
            blocking.add(message);
        }

        private void warning(String message) {
            all.add(message);
            warnings.add(message);
        }
    }

    /**
     * 按检查项 1-9 顺序计算全部 blocking 与 warnings。
     */
    private ValidationResult computeValidation(String dataType, FetchDataTypeConfig config) {
        ValidationResult result = new ValidationResult();
        if (config == null) {
            return result;
        }
        String dt = dataType != null ? dataType : String.valueOf(config.getDataType());
        List<TaskVariantConfig> taskVariants = config.getTaskVariants();
        List<TaskSetVariantConfig> taskSetVariants = config.getTaskSetVariants();

        // 检查 1：taskVariant / taskSetVariant 的 subType 重复（警告，分别报）
        if (taskVariants != null) {
            Set<Integer> seen = new HashSet<>();
            Set<Integer> reportedDuplicates = new HashSet<>();
            for (TaskVariantConfig tv : taskVariants) {
                if (tv == null) {
                    continue;
                }
                int subType = tv.getSubType();
                if (!seen.add(subType) && reportedDuplicates.add(subType)) {
                    result.warning(String.format(
                            "[dataType=%s taskVariant subType=%d] taskVariant 的 subType=%d 重复定义（subType 重复）",
                            dt, subType, subType));
                }
            }
        }
        if (taskSetVariants != null) {
            Set<Integer> seen = new HashSet<>();
            Set<Integer> reportedDuplicates = new HashSet<>();
            for (TaskSetVariantConfig tsv : taskSetVariants) {
                if (tsv == null) {
                    continue;
                }
                int subType = tsv.getSubType();
                if (!seen.add(subType) && reportedDuplicates.add(subType)) {
                    result.warning(String.format(
                            "[dataType=%s taskSetVariant subType=%d] taskSetVariant 的 subType=%d 重复定义（subType 重复）",
                            dt, subType, subType));
                }
            }
        }

        // 检查 2：taskSetVariant.outputTaskVariantSubType 必须指向本文件内存在的 taskVariant（警告）
        if (taskSetVariants != null) {
            for (TaskSetVariantConfig tsv : taskSetVariants) {
                if (tsv == null) {
                    continue;
                }
                int outputSubType = tsv.getOutputTaskVariantSubType();
                if (config.findTaskVariant(outputSubType) == null) {
                    result.warning(String.format(
                            "[dataType=%s taskSetVariant subType=%d] outputTaskVariantSubType=%d 未指向本文件内存在的 taskVariant",
                            dt, tsv.getSubType(), outputSubType));
                }
            }
        }

        // 检查 3-9：每个模板分别检查（taskVariant 不做 expandParam 检查）
        if (taskVariants != null) {
            for (TaskVariantConfig tv : taskVariants) {
                if (tv == null) {
                    continue;
                }
                String prefix = String.format("[dataType=%s taskVariant subType=%d] ", dt, tv.getSubType());
                collectTemplateValidation(prefix, tv.getRequiredParams(), tv.getOptionalParams(),
                        tv.getParamDefs(), false, null, result);
            }
        }
        if (taskSetVariants != null) {
            for (TaskSetVariantConfig tsv : taskSetVariants) {
                if (tsv == null) {
                    continue;
                }
                String prefix = String.format("[dataType=%s taskSetVariant subType=%d] ", dt, tsv.getSubType());
                collectTemplateValidation(prefix, tsv.getRequiredParams(), tsv.getOptionalParams(),
                        tsv.getParamDefs(), true, tsv.getExpandParam(), result);
            }
        }
        return result;
    }

    /**
     * 收集单个模板（taskVariant 或 taskSetVariant）的检查项 3-9 问题，按检查项顺序追加到 result。
     * 注意：只有「fixed=true 又出现在 requiredParams」进入 blocking；其余全部进入 warnings。
     */
    private void collectTemplateValidation(String prefix,
                                           List<String> requiredParams,
                                           List<String> optionalParams,
                                           Map<String, ParamDef> paramDefs,
                                           boolean checkExpandParam,
                                           String expandParam,
                                           ValidationResult result) {
        Map<String, ParamDef> defs = paramDefs != null ? paramDefs : Collections.emptyMap();

        // 分组名展开、合并去重、必填优先（校验与 fixed+required/fixed+optional 判断都基于这份结果）
        ResolvedParamLists lists = resolveRequiredOptional(defs, requiredParams, optionalParams);

        // 检查 3：requiredParams 与 optionalParams 交集（原始交集 + 展开后交集；只告警，必填优先并从选填移除）
        for (String raw : lists.getRawIntersection()) {
            List<String> covered = resolveParamNames(defs, Collections.singletonList(raw));
            String suffix = "";
            if (!(covered.size() == 1 && Objects.equals(covered.get(0), raw))) {
                suffix = "（展开键：" + joinNames(covered) + "）";
            }
            result.warning(prefix + "参数 " + raw
                    + " 定义矛盾：requiredParams 与 optionalParams 同时出现（requiredParams 优先）" + suffix);
        }
        for (String key : lists.getRemovedFromOptionalNotCovered()) {
            List<String> origins = lists.getOptionalOrigins().get(key);
            result.warning(prefix + describeReference(key, origins, "optionalParams")
                    + "定义矛盾：requiredParams 与 optionalParams 交集（requiredParams 优先，已从 optionalParams 移除）");
        }

        // 检查 4a（唯一阻塞项）：fixed=true 又出现在 requiredParams（展开去重后判断）
        for (String key : lists.getRequired()) {
            ParamDef def = key == null ? null : defs.get(key);
            if (def != null && def.isFixed()) {
                result.blocking(prefix + describeReference(key, lists.getRequiredOrigins().get(key), "requiredParams")
                        + "定义矛盾：fixed 与 requiredParams 同时出现");
            }
        }

        // 检查 4b（警告）：fixed=true 又出现在 optionalParams
        for (String key : lists.getOptional()) {
            ParamDef def = key == null ? null : defs.get(key);
            if (def != null && def.isFixed()) {
                result.warning(prefix + describeReference(key, lists.getOptionalOrigins().get(key), "optionalParams")
                        + "定义矛盾：fixed 与 optionalParams 同时出现");
            }
        }

        // 检查 5：min != null && max != null && min > max（警告）
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            String paramKey = entry.getKey();
            ParamDef def = entry.getValue();
            if (def == null) {
                continue;
            }
            if (def.getMin() != null && def.getMax() != null) {
                BigDecimal min = toBigDecimalOrNull(def.getMin());
                BigDecimal max = toBigDecimalOrNull(def.getMax());
                if (min != null && max != null && min.compareTo(max) > 0) {
                    result.warning(prefix + "参数 " + paramKey + " 定义矛盾：min=" + def.getMin()
                            + " 大于 max=" + def.getMax());
                }
            }
        }

        // 检查 6：fixed=true 时固定值约束（警告；固定值 = fixedValue 优先，否则 default）
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            String paramKey = entry.getKey();
            ParamDef def = entry.getValue();
            if (def == null || !def.isFixed()) {
                continue;
            }
            Object fixedValue = def.effectiveFixedValue();
            if (fixedValue == null) {
                result.warning(prefix + "参数 " + paramKey
                        + " 定义矛盾：fixed 为 true 但 fixedValue 与 default 均为空");
                continue;
            }
            if (def.getChoices() != null && !def.getChoices().isEmpty()
                    && !matchesChoice(fixedValue, def.getChoices())) {
                result.warning(prefix + "参数 " + paramKey
                        + " 定义矛盾：fixed 固定值 " + fixedValue + " 不在 choices 中");
            }
            if (def.getMin() != null || def.getMax() != null) {
                BigDecimal number = toBigDecimalOrNull(fixedValue);
                if (number == null) {
                    result.warning(prefix + "参数 " + paramKey
                            + " 定义矛盾：fixed 固定值 " + fixedValue + " 不是数字，无法与 min/max 比较");
                } else {
                    if (def.getMin() != null) {
                        BigDecimal min = toBigDecimalOrNull(def.getMin());
                        if (min != null && number.compareTo(min) < 0) {
                            result.warning(prefix + "参数 " + paramKey
                                    + " 定义矛盾：fixed 固定值 " + fixedValue + " 小于 min=" + def.getMin()
                                    + "（不满足 min/max 范围）");
                        }
                    }
                    if (def.getMax() != null) {
                        BigDecimal max = toBigDecimalOrNull(def.getMax());
                        if (max != null && number.compareTo(max) > 0) {
                            result.warning(prefix + "参数 " + paramKey
                                    + " 定义矛盾：fixed 固定值 " + fixedValue + " 大于 max=" + def.getMax()
                                    + "（不满足 min/max 范围）");
                        }
                    }
                }
            }
        }

        // 检查 7：默认值约束（choices / min / max；警告）
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            String paramKey = entry.getKey();
            ParamDef def = entry.getValue();
            if (def == null) {
                continue;
            }
            Object defaultValue = def.getDefaultValue();
            if (defaultValue == null) {
                continue;
            }
            if (def.getChoices() != null && !def.getChoices().isEmpty()
                    && !matchesChoice(defaultValue, def.getChoices())) {
                result.warning(prefix + "参数 " + paramKey
                        + " 定义矛盾：choices 不包含 default=" + defaultValue);
            }
            if (def.getMin() != null || def.getMax() != null) {
                BigDecimal number = toBigDecimalOrNull(defaultValue);
                if (number == null) {
                    result.warning(prefix + "参数 " + paramKey
                            + " 定义矛盾：default=" + defaultValue + " 不是数字，无法与 min/max 比较");
                } else {
                    if (def.getMin() != null) {
                        BigDecimal min = toBigDecimalOrNull(def.getMin());
                        if (min != null && number.compareTo(min) < 0) {
                            result.warning(prefix + "参数 " + paramKey
                                    + " 定义矛盾：default=" + defaultValue + " 小于 min=" + def.getMin()
                                    + "（不满足 min/max 范围）");
                        }
                    }
                    if (def.getMax() != null) {
                        BigDecimal max = toBigDecimalOrNull(def.getMax());
                        if (max != null && number.compareTo(max) > 0) {
                            result.warning(prefix + "参数 " + paramKey
                                    + " 定义矛盾：default=" + defaultValue + " 大于 max=" + def.getMax()
                                    + "（不满足 min/max 范围）");
                        }
                    }
                }
            }
        }

        // 检查 8：conflictsWith / dependsOn 引用检查（警告）
        for (Map.Entry<String, ParamDef> entry : defs.entrySet()) {
            String paramKey = entry.getKey();
            ParamDef def = entry.getValue();
            if (def == null) {
                continue;
            }
            checkReferenceList(prefix, paramKey, "conflictsWith", def.getConflictsWith(), defs, result);
            checkReferenceList(prefix, paramKey, "dependsOn", def.getDependsOn(), defs, result);
        }

        // 检查 9：requiredParams / optionalParams 展开后悬空引用（警告）
        for (String key : lists.getRequired()) {
            if (!defs.containsKey(key)) {
                result.warning(prefix + "requiredParams 引用参数 " + key
                        + " 不存在（既非 paramDefs 精确键，也无 " + key + ".* 前缀匹配，悬空引用）");
            }
        }
        for (String key : lists.getOptional()) {
            if (!defs.containsKey(key)) {
                result.warning(prefix + "optionalParams 引用参数 " + key
                        + " 不存在（既非 paramDefs 精确键，也无 " + key + ".* 前缀匹配，悬空引用）");
            }
        }

        // 检查 9：taskSetVariant 的 expandParam 悬空展开项（警告；不按分组名展开，不要求在 required/optional 中）
        if (checkExpandParam) {
            if (expandParam == null || expandParam.isBlank()) {
                result.warning(prefix + "expandParam 为空（悬空展开项）");
            } else if (!isExactOrGroupReference(defs, expandParam)) {
                result.warning(prefix + "expandParam 引用参数 " + expandParam
                        + " 不存在（既非 paramDefs 精确键，也无 " + expandParam + ".* 前缀匹配，悬空展开项）");
            }
        }
    }

    /**
     * 检查一个参数上的 conflictsWith / dependsOn 引用列表（只追加 warnings）。
     */
    private void checkReferenceList(String prefix,
                                    String paramKey,
                                    String fieldName,
                                    List<String> references,
                                    Map<String, ParamDef> defs,
                                    ValidationResult result) {
        if (references == null) {
            return;
        }
        for (String raw : references) {
            if (raw == null || raw.isBlank()) {
                result.warning(prefix + "参数 " + paramKey + " 定义矛盾：" + fieldName
                        + " 引用 " + raw + " 不存在（空引用）");
                continue;
            }
            List<String> resolved;
            if (defs.containsKey(raw)) {
                // 精确键优先：解析结果就是自身
                resolved = Collections.singletonList(raw);
            } else {
                List<String> expanded = new ArrayList<>();
                String refPrefix = raw + ".";
                for (String defKey : defs.keySet()) {
                    if (defKey != null && defKey.startsWith(refPrefix)) {
                        expanded.add(defKey);
                    }
                }
                if (expanded.isEmpty()) {
                    result.warning(prefix + "参数 " + paramKey + " 定义矛盾：" + fieldName
                            + " 引用 " + raw + " 不存在");
                    continue;
                }
                resolved = expanded;
            }

            boolean allCurrentKey = !resolved.isEmpty()
                    && resolved.stream().allMatch(k -> Objects.equals(paramKey, k));
            if (allCurrentKey) {
                result.warning(prefix + "参数 " + paramKey + " 定义矛盾：" + fieldName
                        + " 引用自身 " + raw);
            } else if (resolved.size() > 1) {
                result.warning(prefix + "参数 " + paramKey + " 定义矛盾：" + fieldName
                        + " 引用 " + raw + " 有歧义（前缀匹配到多个参数：" + joinNames(resolved) + "）");
            }
            // 解析到唯一一个其他存在参数：允许（含 A conflictsWith B 与 B conflictsWith A 互相声明）
        }
    }

    /**
     * 判断 name 是否是 paramDefs 的精确键，或者存在 paramDefs 键以 {@code name + "."} 开头（分组名）。
     */
    private static boolean isExactOrGroupReference(Map<String, ParamDef> defs, String name) {
        if (name == null) {
            return false;
        }
        if (defs.containsKey(name)) {
            return true;
        }
        String prefix = name + ".";
        for (String defKey : defs.keySet()) {
            if (defKey != null && defKey.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 生成参数描述片段（用于后接「定义矛盾：...」）：若原始引用名就是该键本身则只输出「参数 key 」（带尾部空格）；
     * 若由分组名展开得到则附带原始引用名，例如「参数 trade_dates.start_date（由 requiredParams 中的 trade_dates 展开）」。
     */
    private static String describeReference(String key, List<String> origins, String listName) {
        if (origins == null || origins.isEmpty()
                || (origins.size() == 1 && Objects.equals(origins.get(0), key))) {
            return "参数 " + key + " ";
        }
        return "参数 " + key + "（由 " + listName + " 中的 " + joinNames(origins) + " 展开）";
    }

    private static String joinNames(List<String> names) {
        List<String> parts = new ArrayList<>();
        for (String name : names) {
            parts.add(String.valueOf(name));
        }
        return String.join(", ", parts);
    }

    /**
     * 把 JSON 数字统一转成 BigDecimal 后比较：支持 Integer/Long/Double/Float/BigDecimal/BigInteger 等；
     * Double 用 {@link BigDecimal#valueOf(double)} 避免二进制精度误差；非数字或 NaN/Infinity 返回 null。
     */
    private static BigDecimal toBigDecimalOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        if (value instanceof BigInteger) {
            return new BigDecimal((BigInteger) value);
        }
        if (value instanceof Double) {
            double d = (Double) value;
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return null;
            }
            return BigDecimal.valueOf(d);
        }
        if (value instanceof Float) {
            float f = (Float) value;
            if (Float.isNaN(f) || Float.isInfinite(f)) {
                return null;
            }
            return new BigDecimal(Float.toString(f));
        }
        if (value instanceof Number) {
            try {
                return new BigDecimal(value.toString());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * choices 匹配：两边都是数字时用 BigDecimal 数值比较（例如 1 与 1.0 相等），
     * 否则用 {@link Objects#equals(Object, Object)} 原样比较。
     */
    private static boolean matchesChoice(Object value, List<Object> choices) {
        for (Object choice : choices) {
            if (valuesEqual(value, choice)) {
                return true;
            }
        }
        return false;
    }

    private static boolean valuesEqual(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        BigDecimal leftNumber = toBigDecimalOrNull(left);
        BigDecimal rightNumber = toBigDecimalOrNull(right);
        if (leftNumber != null && rightNumber != null) {
            return leftNumber.compareTo(rightNumber) == 0;
        }
        return Objects.equals(left, right);
    }

    // ==================== 对外查询方法（原有签名保持不变） ====================

    /**
     * 获取所有已加载的数据类型配置（只读视图）。
     *
     * @return 不可修改的 dataType -&gt; 配置 映射，迭代顺序与加载顺序一致
     */
    public Map<String, FetchDataTypeConfig> getAllConfigs() {
        return Collections.unmodifiableMap(configMap);
    }

    /**
     * 获取指定数据类型的配置。
     *
     * @param dataType 数据类型标识，如 {@code "index_quote"}
     * @return 对应配置，未找到时返回 {@code null}
     */
    public FetchDataTypeConfig findConfig(String dataType) {
        return configMap.get(dataType);
    }

    /**
     * 获取所有支持的数据类型名称列表。
     * 返回顺序与加载顺序一致（底层使用 {@link LinkedHashMap}）。
     *
     * @return 数据类型名称列表
     */
    public List<String> listAllDataTypes() {
        return List.copyOf(configMap.keySet());
    }

    /**
     * 查找指定数据类型和 subType 的 taskVariant 配置。
     *
     * @param dataType 数据类型标识
     * @param subType  task_sub_type 编号
     * @return 对应的 taskVariant 配置，未找到时返回 {@code null}
     */
    public TaskVariantConfig findTaskVariant(String dataType, int subType) {
        FetchDataTypeConfig config = configMap.get(dataType);
        if (config == null) return null;
        return config.findTaskVariant(subType);
    }

    /**
     * 查找指定数据类型和 subType 的 taskSetVariant 配置。
     *
     * @param dataType 数据类型标识
     * @param subType  task_set_sub_type 编号
     * @return 对应的 taskSetVariant 配置，未找到时返回 {@code null}
     */
    public TaskSetVariantConfig findTaskSetVariant(String dataType, int subType) {
        FetchDataTypeConfig config = configMap.get(dataType);
        if (config == null) return null;
        return config.findTaskSetVariant(subType);
    }

    /**
     * 读取 JSON 配置：baseDir 非空时读 {@code baseDir.resolve(path)} 的文件系统文件；
     * baseDir 为空时读 classpath 资源。
     */
    private <T> T readJson(String path, Class<T> clazz) throws IOException {
        InputStream inputStream;
        if (baseDir != null) {
            inputStream = new FileSystemResource(baseDir.resolve(path)).getInputStream();
        } else {
            inputStream = new ClassPathResource(path).getInputStream();
        }
        try (InputStream stream = inputStream) {
            return objectMapper.readValue(stream, clazz);
        }
    }
}
