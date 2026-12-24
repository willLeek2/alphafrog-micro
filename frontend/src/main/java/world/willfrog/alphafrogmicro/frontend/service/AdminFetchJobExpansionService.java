package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSONObject;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.fetchcatalog.FetchCatalogConfigLoader;
import world.willfrog.alphafrogmicro.common.fetchcatalog.TaskSetVariantConfig;
import world.willfrog.alphafrogmicro.common.fetchcatalog.TaskVariantConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.utils.TsCodeListParser;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Admin Fetch Job 任务展开服务（只负责把 tasks / task_sets / fetch_info 展开成扁平的 LeafTask，
 * 并做统一参数解析与校验；不再负责派发）。
 *
 * <p>v1.7 起：
 * <ul>
 *   <li>所有参数解析/校验走 {@link FetchParamDefinitionService}（固定值、默认值、必填、类型、范围、枚举、
 *       互斥、依赖）；错误收集为 {@link FetchParamValidationError} 列表，一次性报告多条；</li>
 *   <li>派发完全交给 {@link FetchControlService#dispatchJobAsync}，本类不再依赖 RabbitMQ、Dubbo、
 *       旧限速器（rateLimitingService）和任务 DAO；</li>
 *   <li>叶子任务数量上限读取热配置 {@code max_leaf_tasks}（默认 5000），展开过程中早期中止防 OOM。</li>
 * </ul>
 * </p>
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AdminFetchJobExpansionService {

    private static final int DEFAULT_LIMIT = 5000;
    private static final int MAX_PARAM_ERRORS = 200;

    private final FetchCatalogConfigLoader catalogLoader;
    private final FetchParamDefinitionService paramDefinitionService;
    private final AdminFetchConfig adminFetchConfig;

    @PostConstruct
    public void init() {
        AdminFetchJobMeta.refresh(catalogLoader);
    }

    // fetch_info 里的类型到任务名的映射
    private static final Map<String, String> INFO_TASK_NAME = Map.of(
            "fund", "fund_info",
            "stock", "stock_info",
            "index", "index_info"
    );

    // ==================== 展开逻辑 ====================

    /**
     * 展开并校验：任何参数校验错误都会抛出 {@link FetchParamValidationException}（携带全部错误）。
     */
    public List<LeafTask> expandJobBody(Map<String, Object> body, String mode) {
        List<FetchParamValidationError> errors = new ArrayList<>();
        List<LeafTask> leafTasks = expandJobBodyCollectingErrors(body, mode, errors);
        if (!errors.isEmpty()) {
            throw new FetchParamValidationException(errors);
        }
        return leafTasks;
    }

    /**
     * 展开并收集错误（预览用）：参数类错误追加到 errors 列表，不抛异常；
     * 结构性错误（task_name 缺失、task_sets 配置非法等）仍抛 IllegalArgumentException。
     */
    public List<LeafTask> expandJobBodyCollectingErrors(Map<String, Object> body, String mode,
                                                                    List<FetchParamValidationError> errors) {
        List<LeafTask> leafTasks = new ArrayList<>();
        if (body == null) {
            return leafTasks;
        }
        if ("tasks".equals(mode) || "all".equals(mode)) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> tasks = (List<Map<String, Object>>) body.get("tasks");
            if (tasks != null && !tasks.isEmpty()) {
                leafTasks.addAll(expandRawTasks(tasks, "TASK", errors));
            }
        }
        if ("task_sets".equals(mode) || "all".equals(mode)) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> taskSets = (List<Map<String, Object>>) body.get("task_sets");
            if (taskSets != null && !taskSets.isEmpty()) {
                leafTasks.addAll(expandTaskSets(taskSets, errors));
            }
        }
        if ("fetch_info".equals(mode) || "all".equals(mode)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fetchInfo = (Map<String, Object>) body.get("fetch_info");
            if (fetchInfo != null && !fetchInfo.isEmpty()) {
                leafTasks.addAll(expandFetchInfo(fetchInfo, errors));
            }
        }
        return leafTasks;
    }

    private List<LeafTask> expandRawTasks(List<Map<String, Object>> tasks, String sourceKind,
                                          List<FetchParamValidationError> errors) {
        List<LeafTask> result = new ArrayList<>();
        for (int i = 0; i < tasks.size(); i++) {
            Map<String, Object> raw = tasks.get(i);
            LeafTask normalized = normalizeSingleTask(raw, i, errors);
            if (normalized == null) {
                continue;
            }
            for (LeafTask leaf : splitExplicitIndexCodeBatches(normalized)) {
                leaf.sourceKind = sourceKind;
                leaf.sourceIndex = i;
                leaf.sourceScope = "tasks[" + i + "]";
                leaf.paramsSummary = buildParamsSummary(leaf.taskName, leaf.taskParams);
                leaf.inputParams = JSONObject.toJSONString(raw);
                leaf.dispatchPayload = buildDispatchPayload(leaf.taskUuid, leaf.taskName, leaf.taskSubType, leaf.taskParams);
                result.add(leaf);
            }
        }
        return result;
    }

    private List<LeafTask> expandTaskSets(List<Map<String, Object>> taskSets,
                                          List<FetchParamValidationError> errors) {
        List<LeafTask> result = new ArrayList<>();
        for (int i = 0; i < taskSets.size(); i++) {
            List<LeafTask> leaves = expandSingleTaskSet(taskSets.get(i), i, errors);
            for (LeafTask leaf : leaves) {
                leaf.sourceScope = "task_sets[" + i + "]";
            }
            result.addAll(leaves);
        }
        return result;
    }

    /**
     * 核心展开逻辑：基于 JSON 配置的 expandStrategy 做通用展开。
     * 先对任务组配置做统一定义校验/默认值合并（{@link FetchParamDefinitionService#applyTaskSetDefaults}），
     * 展开后的每个叶子参数再按输出任务变体做一次解析校验。
     */
    private List<LeafTask> expandSingleTaskSet(Map<String, Object> rawTask, int index,
                                               List<FetchParamValidationError> errors) {
        String scope = "task_sets[" + index + "]";
        String taskName = getTaskName(rawTask);
        if (taskName == null || taskName.isBlank()) {
            throw new IllegalArgumentException(scope + " 缺少 task_name");
        }

        int taskSetSubType = getIntValue(rawTask.get("task_set_sub_type"), 1);
        // 兼容旧协议：如果传的是 task_sub_type 且没有 task_set_sub_type
        if (rawTask.get("task_set_sub_type") == null && rawTask.get("task_sub_type") != null) {
            taskSetSubType = getIntValue(rawTask.get("task_sub_type"), 1);
        }

        TaskSetVariantConfig config = catalogLoader.findTaskSetVariant(taskName, taskSetSubType);
        if (config == null) {
            addError(errors, new FetchParamValidationError(
                    scope + ".task_name",
                    FetchParamDefinitionService.CODE_UNKNOWN_TASK,
                    "未知的任务类型: " + taskName + " (taskSetSubType=" + taskSetSubType + ")"), MAX_PARAM_ERRORS);
            return List.of();
        }

        String expandStrategy = config.getExpandStrategy();
        int outputTaskSubType = config.getOutputTaskVariantSubType();

        // 统一定义校验 + 固定值/默认值合并（返回副本 working，不修改入参）
        Map<String, Object> working = paramDefinitionService.applyTaskSetDefaults(
                config, taskName, rawTask, scope, errors, MAX_PARAM_ERRORS);

        Map<String, Object> baseParams = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> taskParams = (Map<String, Object>) working.get("task_params");
        if (taskParams != null) {
            baseParams.putAll(taskParams);
        }
        Set<String> skipKeys = Set.of("task_name", "task_type", "task_sub_type", "task_subtype", "taskSubType",
                "task_set_sub_type", "task_params", "trade_dates", "date_range",
                "task_set_mode", "expand_mode", "offset_range", "offset_start", "offset_end", "offset_step",
                "execution_options");
        for (Map.Entry<String, Object> entry : working.entrySet()) {
            if (skipKeys.contains(entry.getKey())) continue;
            if (!baseParams.containsKey(entry.getKey())) {
                baseParams.put(entry.getKey(), entry.getValue());
            }
        }

        // 处理双层分页参数：如果 JSON 配置了 api_offset_start/end/step，从 offset_range 或顶层读取
        if (config.hasFlag("secondary_paging")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> offsetRange = working.get("offset_range") == null ? null : (Map<String, Object>) working.get("offset_range");
            int apiStart = 0, apiEnd = 0, apiStep = 0;
            if (offsetRange != null) {
                Object startObj = offsetRange.get("start");
                if (startObj == null) startObj = offsetRange.get("offset_start");
                Object endObj = offsetRange.get("end");
                if (endObj == null) endObj = offsetRange.get("offset_end");
                Object stepObj = offsetRange.get("step");
                if (stepObj == null) stepObj = offsetRange.get("offset_step");
                apiStart = startObj != null ? getIntValue(startObj, 0) : 0;
                apiEnd = endObj != null ? getIntValue(endObj, 0) : 0;
                apiStep = stepObj != null ? getIntValue(stepObj, 0) : 0;
            }
            if (!baseParams.containsKey("api_offset_start")) baseParams.put("api_offset_start", apiStart);
            if (!baseParams.containsKey("api_offset_end")) baseParams.put("api_offset_end", apiEnd);
            if (!baseParams.containsKey("api_offset_step")) baseParams.put("api_offset_step", apiStep);
        }

        int maxLeafTasks = maxLeafTasks();
        List<Map<String, Object>> expandedParamsList = new ArrayList<>();

        switch (expandStrategy) {
            case "trade_dates" -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> tradeDates = (Map<String, Object>) working.get("trade_dates");
                List<LocalDate> dates = expandTradeDates(tradeDates, index);
                for (LocalDate d : dates) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    String dateStr = dateToString(d);
                    p.put("trade_date", dateStr);
                    // 同时设置 start_date 和 end_date，供按日期范围抓取的任务（如 fund_portfolio）使用
                    p.put("start_date", dateStr);
                    p.put("end_date", dateStr);
                    expandedParamsList.add(p);
                }
            }
            case "offsets" -> {
                List<Integer> offsets = expandOffsets(working, index);
                for (int off : offsets) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    p.put("offset", off);
                    expandedParamsList.add(p);
                }
            }
            case "date_range_with_offsets" -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> dateRange = (Map<String, Object>) working.get("date_range");
                if (dateRange == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_offsets 模式需要 date_range 配置");
                }
                Object startDateRaw = dateRange.get("start_date");
                Object endDateRaw = dateRange.get("end_date");
                if (startDateRaw == null || endDateRaw == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_offsets 模式需要 start_date 和 end_date");
                }
                List<Integer> offsets = expandOffsets(working, index);
                for (int off : offsets) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    p.put("start_date", String.valueOf(startDateRaw));
                    p.put("end_date", String.valueOf(endDateRaw));
                    p.put("offset", off);
                    if (!p.containsKey("limit")) {
                        p.put("limit", 3000);
                    }
                    expandedParamsList.add(p);
                }
            }
            case "trade_dates_with_offsets" -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> tradeDates = (Map<String, Object>) working.get("trade_dates");
                if (tradeDates == null) {
                    throw new IllegalArgumentException(scope + " trade_dates_with_offsets 模式需要 trade_dates 配置");
                }
                List<LocalDate> dates = expandTradeDates(tradeDates, index);
                List<Integer> offsets = expandOffsets(working, index);
                // 笛卡尔积预估检查
                long estimated = (long) dates.size() * offsets.size();
                if (estimated > maxLeafTasks) {
                    throw new IllegalArgumentException(scope + " 笛卡尔积预估任务数 " + estimated + " 超过上限 " + maxLeafTasks);
                }
                for (LocalDate d : dates) {
                    for (int off : offsets) {
                        Map<String, Object> p = new LinkedHashMap<>(baseParams);
                        p.put("trade_date", dateToString(d));
                        p.put("offset", off);
                        expandedParamsList.add(p);
                    }
                }
            }
            case "index_batches" -> {
                int batchSize = readIndexBatchSize(baseParams);
                List<List<String>> explicitBatches = explicitIndexCodeBatches(taskName, baseParams, batchSize);
                if (explicitBatches != null) {
                    for (List<String> codes : explicitBatches) {
                        Map<String, Object> p = new LinkedHashMap<>(baseParams);
                        applyExplicitIndexCodeBatch(p, codes, batchSize);
                        expandedParamsList.add(p);
                    }
                } else {
                    // 未提供清单时保持原有位置切片：index_offset/index_batch_limit 区别于 TuShare 分页的 offset/limit
                    int baseOffset = getIntValue(baseParams.get("index_offset"), getIntValue(baseParams.get("offset"), 0));
                    int indexCountLimit = getIntValue(baseParams.get("index_count_limit"), batchSize);
                    if (indexCountLimit <= 0) indexCountLimit = batchSize;
                    int batchCount = (indexCountLimit + batchSize - 1) / batchSize;
                    for (int b = 0; b < batchCount; b++) {
                        Map<String, Object> p = new LinkedHashMap<>(baseParams);
                        p.put("index_offset", baseOffset + b * batchSize);
                        p.put("index_batch_limit", batchSize);
                        expandedParamsList.add(p);
                    }
                }
            }
            case "trade_dates_with_index_batches" -> {
                // trade_dates_with_index_batches: 交易日 x 指数代码批次笛卡尔积展开
                @SuppressWarnings("unchecked")
                Map<String, Object> tradeDates = (Map<String, Object>) working.get("trade_dates");
                List<LocalDate> dates = expandTradeDates(tradeDates, index);
                int batchSize = readIndexBatchSize(baseParams);
                List<List<String>> explicitBatches = explicitIndexCodeBatches(taskName, baseParams, batchSize);
                if (explicitBatches != null) {
                    for (LocalDate d : dates) {
                        for (List<String> codes : explicitBatches) {
                            Map<String, Object> p = new LinkedHashMap<>(baseParams);
                            p.put("trade_date", dateToString(d));
                            applyExplicitIndexCodeBatch(p, codes, batchSize);
                            expandedParamsList.add(p);
                        }
                    }
                } else {
                    // 未提供清单时保持交易日 x 本地指数位置批次笛卡尔积展开
                    int baseOffset = getIntValue(baseParams.get("index_offset"), getIntValue(baseParams.get("offset"), 0));
                    int indexCountLimit = getIntValue(baseParams.get("index_count_limit"), batchSize);
                    if (indexCountLimit <= 0) indexCountLimit = batchSize;
                    int batchCount = (indexCountLimit + batchSize - 1) / batchSize;
                    for (LocalDate d : dates) {
                        for (int b = 0; b < batchCount; b++) {
                            Map<String, Object> p = new LinkedHashMap<>(baseParams);
                            p.put("trade_date", dateToString(d));
                            p.put("index_offset", baseOffset + b * batchSize);
                            p.put("index_batch_limit", batchSize);
                            expandedParamsList.add(p);
                        }
                    }
                }
            }
            case "date_range_with_index_batches" -> {
                // date_range_with_index_batches: 固定日期范围 x 指数代码批次笛卡尔积展开
                @SuppressWarnings("unchecked")
                Map<String, Object> dateRange = (Map<String, Object>) working.get("date_range");
                if (dateRange == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_index_batches 模式需要 date_range 配置");
                }
                Object startDateRaw = dateRange.get("start_date");
                Object endDateRaw = dateRange.get("end_date");
                if (startDateRaw == null || endDateRaw == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_index_batches 模式需要 start_date 和 end_date");
                }
                int batchSize = readIndexBatchSize(baseParams);
                List<List<String>> explicitBatches = explicitIndexCodeBatches(taskName, baseParams, batchSize);
                if (explicitBatches != null) {
                    for (List<String> codes : explicitBatches) {
                        Map<String, Object> p = new LinkedHashMap<>(baseParams);
                        p.put("start_date", String.valueOf(startDateRaw));
                        p.put("end_date", String.valueOf(endDateRaw));
                        applyExplicitIndexCodeBatch(p, codes, batchSize);
                        expandedParamsList.add(p);
                    }
                } else {
                    // 未提供清单时保持固定日期范围 x 本地指数位置批次笛卡尔积展开
                    int baseOffset = getIntValue(baseParams.get("index_offset"), getIntValue(baseParams.get("offset"), 0));
                    int indexCountLimit = getIntValue(baseParams.get("index_count_limit"), batchSize);
                    if (indexCountLimit <= 0) indexCountLimit = batchSize;
                    int batchCount = (indexCountLimit + batchSize - 1) / batchSize;
                    for (int b = 0; b < batchCount; b++) {
                        Map<String, Object> p = new LinkedHashMap<>(baseParams);
                        p.put("start_date", String.valueOf(startDateRaw));
                        p.put("end_date", String.valueOf(endDateRaw));
                        p.put("index_offset", baseOffset + b * batchSize);
                        p.put("index_batch_limit", batchSize);
                        expandedParamsList.add(p);
                    }
                }
            }
            case "fund_batches" -> {
                // fund_batches: 按本地场外基金分批展开，使用 fund_offset/fund_batch_limit 区分于 TuShare 分页 offset/limit。
                int baseOffset = getIntValue(baseParams.get("fund_offset"), 0);
                int batchSize = readFundBatchSize(baseParams);
                int fundCountLimit = getIntValue(baseParams.get("fund_count_limit"), batchSize);
                if (fundCountLimit <= 0) fundCountLimit = batchSize;
                int batchCount = (fundCountLimit + batchSize - 1) / batchSize;
                for (int b = 0; b < batchCount; b++) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    p.put("fund_offset", baseOffset + b * batchSize);
                    p.put("fund_batch_limit", batchSize);
                    expandedParamsList.add(p);
                }
            }
            case "date_range_with_fund_batches" -> {
                // date_range_with_fund_batches: 固定日期范围 x 本地场外基金批次笛卡尔积展开
                @SuppressWarnings("unchecked")
                Map<String, Object> dateRange = (Map<String, Object>) working.get("date_range");
                if (dateRange == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_fund_batches 模式需要 date_range 配置");
                }
                Object startDateRaw = dateRange.get("start_date");
                Object endDateRaw = dateRange.get("end_date");
                if (startDateRaw == null || endDateRaw == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_fund_batches 模式需要 start_date 和 end_date");
                }
                int baseOffset = getIntValue(baseParams.get("fund_offset"), 0);
                int batchSize = readFundBatchSize(baseParams);
                int fundCountLimit = getIntValue(baseParams.get("fund_count_limit"), batchSize);
                if (fundCountLimit <= 0) fundCountLimit = batchSize;
                int batchCount = (fundCountLimit + batchSize - 1) / batchSize;
                for (int b = 0; b < batchCount; b++) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    p.put("start_date", String.valueOf(startDateRaw));
                    p.put("end_date", String.valueOf(endDateRaw));
                    p.put("fund_offset", baseOffset + b * batchSize);
                    p.put("fund_batch_limit", batchSize);
                    if (!p.containsKey("limit")) {
                        p.put("limit", 5000);
                    }
                    expandedParamsList.add(p);
                }
            }
            case "etf_batches" -> {
                // etf_batches: 按本地 ETF 分批展开，使用 etf_offset/etf_batch_limit 区分于 TuShare 分页 offset/limit。
                int baseOffset = getIntValue(baseParams.get("etf_offset"), 0);
                int batchSize = readEtfBatchSize(baseParams);
                int etfCountLimit = getIntValue(baseParams.get("etf_count_limit"), batchSize);
                if (etfCountLimit <= 0) etfCountLimit = batchSize;
                int batchCount = (etfCountLimit + batchSize - 1) / batchSize;
                for (int b = 0; b < batchCount; b++) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    p.put("etf_offset", baseOffset + b * batchSize);
                    p.put("etf_batch_limit", batchSize);
                    expandedParamsList.add(p);
                }
            }
            case "date_range_with_etf_batches" -> {
                // date_range_with_etf_batches: 固定日期范围 x 本地 ETF 批次笛卡尔积展开
                @SuppressWarnings("unchecked")
                Map<String, Object> dateRange = (Map<String, Object>) working.get("date_range");
                if (dateRange == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_etf_batches 模式需要 date_range 配置");
                }
                Object startDateRaw = dateRange.get("start_date");
                Object endDateRaw = dateRange.get("end_date");
                if (startDateRaw == null || endDateRaw == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_etf_batches 模式需要 start_date 和 end_date");
                }
                int baseOffset = getIntValue(baseParams.get("etf_offset"), 0);
                int batchSize = readEtfBatchSize(baseParams);
                int etfCountLimit = getIntValue(baseParams.get("etf_count_limit"), batchSize);
                if (etfCountLimit <= 0) etfCountLimit = batchSize;
                int batchCount = (etfCountLimit + batchSize - 1) / batchSize;
                for (int b = 0; b < batchCount; b++) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    p.put("start_date", String.valueOf(startDateRaw));
                    p.put("end_date", String.valueOf(endDateRaw));
                    p.put("etf_offset", baseOffset + b * batchSize);
                    p.put("etf_batch_limit", batchSize);
                    expandedParamsList.add(p);
                }
            }
            case "date_range_with_api_offsets" -> {
                // date_range_with_api_offsets: 固定日期范围 + 按 TuShare offset/limit 直接分页展开
                @SuppressWarnings("unchecked")
                Map<String, Object> dateRange = (Map<String, Object>) working.get("date_range");
                if (dateRange == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_api_offsets 模式需要 date_range 配置");
                }
                Object startDateRaw = dateRange.get("start_date");
                Object endDateRaw = dateRange.get("end_date");
                if (startDateRaw == null || endDateRaw == null) {
                    throw new IllegalArgumentException(scope + " date_range_with_api_offsets 模式需要 start_date 和 end_date");
                }
                int baseOffset = getIntValue(baseParams.get("offset"), 0);
                int step = getIntValue(baseParams.get("limit"), 2000);
                int taskCount = getIntValue(baseParams.get("task_count"), 1);
                if (step <= 0) step = 2000;
                if (taskCount <= 0) taskCount = 1;
                for (int i = 0; i < taskCount; i++) {
                    Map<String, Object> p = new LinkedHashMap<>(baseParams);
                    p.put("start_date", String.valueOf(startDateRaw));
                    p.put("end_date", String.valueOf(endDateRaw));
                    p.put("offset", baseOffset + i * step);
                    p.put("limit", step);
                    expandedParamsList.add(p);
                }
            }
            default -> throw new IllegalArgumentException("不支持的 expandStrategy: " + expandStrategy);
        }

        // 早期中止：如果展开结果超出上限，立即抛出异常避免 OOM（上限来自热配置 max_leaf_tasks）
        if (expandedParamsList.size() > maxLeafTasks) {
            throw new IllegalArgumentException(
                    scope + " 展开后任务数 " + expandedParamsList.size()
                            + " 超过上限 " + maxLeafTasks);
        }

        // 叶子参数按输出任务变体做统一解析与校验（固定值/默认值/类型/范围/枚举/互斥/依赖）
        TaskVariantConfig outputVariantConfig = catalogLoader.findTaskVariant(taskName, outputTaskSubType);
        if (outputVariantConfig == null) {
            addError(errors, new FetchParamValidationError(
                    scope + ".task_name",
                    FetchParamDefinitionService.CODE_UNKNOWN_TASK,
                    "未知的输出任务类型: " + taskName + " (subType=" + outputTaskSubType + ")"), MAX_PARAM_ERRORS);
        }

        List<LeafTask> result = new ArrayList<>();
        for (int i = 0; i < expandedParamsList.size(); i++) {
            Map<String, Object> p = expandedParamsList.get(i);
            Map<String, Object> resolved = paramDefinitionService.resolveTaskVariantWithConfig(
                    taskName, outputTaskSubType, outputVariantConfig, p, scope, errors, MAX_PARAM_ERRORS);
            LeafTask leaf = new LeafTask();
            leaf.taskName = taskName;
            leaf.taskSubType = outputTaskSubType;
            leaf.taskParams = resolved;
            leaf.sourceKind = "TASK_SET";
            leaf.sourceIndex = index;
            leaf.taskSetMode = expandStrategy;
            leaf.paramsSummary = buildParamsSummary(taskName, resolved);
            leaf.inputParams = JSONObject.toJSONString(rawTask);
            leaf.dispatchPayload = buildDispatchPayload(leaf.taskUuid, taskName, outputTaskSubType, resolved);
            result.add(leaf);
        }
        return result;
    }

    private List<LeafTask> expandFetchInfo(Map<String, Object> fetchInfoCfg,
                                           List<FetchParamValidationError> errors) {
        List<LeafTask> result = new ArrayList<>();
        int idx = 0;
        for (Map.Entry<String, Object> entry : fetchInfoCfg.entrySet()) {
            String infoType = entry.getKey();
            if (!INFO_TASK_NAME.containsKey(infoType)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> settings = entry.getValue() == null ? Map.of() : (Map<String, Object>) entry.getValue();
            boolean enabled = settings.get("enabled") == null || Boolean.TRUE.equals(settings.get("enabled"));
            if (!enabled) {
                continue;
            }
            Object market = settings.get("market");
            int limit = getIntValue(settings.get("limit"), DEFAULT_LIMIT);
            int offset = getIntValue(settings.get("offset"), 0);

            Map<String, Object> params = new LinkedHashMap<>();
            params.put("offset", offset);
            params.put("limit", limit);
            if (market != null && !String.valueOf(market).isBlank()) {
                params.put("market", String.valueOf(market));
            }

            String taskName = INFO_TASK_NAME.get(infoType);
            String scope = "fetch_info." + infoType;
            TaskVariantConfig config = catalogLoader.findTaskVariant(taskName, 1);
            if (config == null) {
                addError(errors, new FetchParamValidationError(
                        scope + ".task_name",
                        FetchParamDefinitionService.CODE_UNKNOWN_TASK,
                        "未知的任务类型: " + taskName + " (subType=1)"), MAX_PARAM_ERRORS);
                continue;
            }
            Map<String, Object> resolved = paramDefinitionService.resolveTaskVariantWithConfig(
                    taskName, 1, config, params, scope, errors, MAX_PARAM_ERRORS);

            LeafTask leaf = new LeafTask();
            leaf.taskName = taskName;
            leaf.taskSubType = 1;
            leaf.taskParams = resolved;
            leaf.sourceKind = "FETCH_INFO";
            leaf.sourceIndex = idx++;
            leaf.sourceScope = scope;
            leaf.paramsSummary = buildParamsSummary(leaf.taskName, resolved);
            leaf.inputParams = JSONObject.toJSONString(settings);
            leaf.dispatchPayload = buildDispatchPayload(leaf.taskUuid, leaf.taskName, leaf.taskSubType, resolved);
            result.add(leaf);
        }
        return result;
    }

    private LeafTask normalizeSingleTask(Map<String, Object> raw, int index,
                                         List<FetchParamValidationError> errors) {
        String scope = "tasks[" + index + "]";
        String taskName = getTaskName(raw);
        if (taskName == null || taskName.isBlank()) {
            throw new IllegalArgumentException(scope + " 缺少 task_name");
        }
        int taskSubType = getIntValue(raw.get("task_sub_type"), 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> taskParams = raw.get("task_params") == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>((Map<String, Object>) raw.get("task_params"));

        Set<String> skipKeys = Set.of("task_name", "task_type", "task_sub_type", "task_subtype", "taskSubType", "task_params", "execution_options");
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (skipKeys.contains(entry.getKey())) continue;
            if (!taskParams.containsKey(entry.getKey())) {
                taskParams.put(entry.getKey(), entry.getValue());
            }
        }

        TaskVariantConfig config = catalogLoader.findTaskVariant(taskName, taskSubType);
        if (config == null) {
            addError(errors, new FetchParamValidationError(
                    scope + ".task_name",
                    FetchParamDefinitionService.CODE_UNKNOWN_TASK,
                    "未知的任务类型: " + taskName + " (subType=" + taskSubType + ")"), MAX_PARAM_ERRORS);
            // 未知任务仍保留原参数继续（后续无任务变体可校验）
        }
        Map<String, Object> resolved = paramDefinitionService.resolveTaskVariantWithConfig(
                taskName, taskSubType, config, taskParams, scope, errors, MAX_PARAM_ERRORS);

        LeafTask leaf = new LeafTask();
        leaf.taskName = taskName;
        leaf.taskSubType = taskSubType;
        leaf.taskParams = resolved;
        return leaf;
    }

    // ==================== 日期 / Offset 工具方法 ====================

    private List<LocalDate> expandTradeDates(Map<String, Object> tradeDates, int index) {
        if (tradeDates == null) {
            throw new IllegalArgumentException("task_sets[" + index + "] trade_dates 不能为空");
        }
        String startStr = tradeDates.get("start_date") != null ? tradeDates.get("start_date").toString().trim() : null;
        String endStr = tradeDates.get("end_date") != null ? tradeDates.get("end_date").toString().trim() : null;
        if (startStr == null || startStr.isBlank() || endStr == null || endStr.isBlank()) {
            throw new IllegalArgumentException("task_sets[" + index + "] trade_dates 缺少 start_date 或 end_date");
        }
        LocalDate start = parseDateValue(startStr);
        LocalDate end = parseDateValue(endStr);
        if (start == null || end == null) {
            throw new IllegalArgumentException("task_sets[" + index + "] trade_dates 日期格式不正确，应为 yyyyMMdd");
        }
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("task_sets[" + index + "] 结束日期早于开始日期");
        }
        List<LocalDate> dates = new ArrayList<>();
        LocalDate current = start;
        while (!current.isAfter(end)) {
            dates.add(current);
            current = current.plusDays(1);
        }
        return dates;
    }

    private List<Integer> expandOffsets(Map<String, Object> rawTask, int index) {
        @SuppressWarnings("unchecked")
        Map<String, Object> offsetRange = rawTask.get("offset_range") == null ? null : (Map<String, Object>) rawTask.get("offset_range");
        Object start, end, step;
        if (offsetRange != null) {
            start = offsetRange.get("start");
            if (start == null) start = offsetRange.get("offset_start");
            end = offsetRange.get("end");
            if (end == null) end = offsetRange.get("offset_end");
            step = offsetRange.get("step");
            if (step == null) step = offsetRange.get("offset_step");
        } else {
            start = rawTask.get("offset_start");
            end = rawTask.get("offset_end");
            step = rawTask.get("offset_step");
        }
        if (step == null) {
            Object limitValue = rawTask.get("limit");
            if (limitValue == null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> taskParams = rawTask.get("task_params") == null ? null : (Map<String, Object>) rawTask.get("task_params");
                if (taskParams != null) {
                    limitValue = taskParams.get("limit");
                }
            }
            step = limitValue != null ? limitValue : DEFAULT_LIMIT;
        }

        int s = parseIntValue(start, "offset_start", index);
        int e = parseIntValue(end, "offset_end", index);
        int st = parseIntValue(step, "offset_step", index);
        if (st <= 0) {
            throw new IllegalArgumentException("task_sets[" + index + "] offset_step 必须大于 0");
        }
        if (e < s) {
            throw new IllegalArgumentException("task_sets[" + index + "] offset_end 小于 offset_start");
        }
        List<Integer> offsets = new ArrayList<>();
        int current = s;
        while (current <= e) {
            offsets.add(current);
            current += st;
        }
        return offsets;
    }

    public LocalDate parseDateValue(Object value) {
        if (value == null) return null;
        String raw = value.toString().trim();
        try {
            return LocalDate.parse(raw, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (Exception e) {
            return null;
        }
    }

    public String dateToString(LocalDate date) {
        return date.format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    public int parseIntValue(Object value, String fieldName, int index) {
        if (value == null) {
            throw new IllegalArgumentException("task_sets[" + index + "] 缺少 " + fieldName);
        }
        try {
            if (value instanceof Number n) {
                return n.intValue();
            }
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("task_sets[" + index + "] " + fieldName + " 必须是整数");
        }
    }

    public String normalizeTaskSetMode(Map<String, Object> rawTask) {
        Object modeRaw = rawTask.get("task_set_mode");
        if (modeRaw == null) {
            modeRaw = rawTask.get("expand_mode");
        }
        if (modeRaw == null) {
            if (rawTask.containsKey("date_range") && (rawTask.containsKey("offset_range") || rawTask.containsKey("offset_start"))) {
                return "date_range_with_offsets";
            }
            if (rawTask.containsKey("offset_range") || rawTask.containsKey("offset_start") || rawTask.containsKey("offset_end")) {
                if (rawTask.containsKey("trade_dates")) {
                    return "trade_dates_with_offsets";
                }
                return "offsets";
            }
            return "trade_dates";
        }
        return modeRaw.toString().trim().toLowerCase();
    }

    public String getTaskName(Map<String, Object> raw) {
        Object name = raw.get("task_name");
        if (name == null) {
            name = raw.get("task_type");
        }
        return name == null ? null : name.toString().trim();
    }

    public String buildDispatchPayload(String taskUuid, String taskName, int taskSubType, Map<String, Object> taskParams) {
        JSONObject payload = new JSONObject();
        payload.put("task_type", "fetch");
        payload.put("task_name", taskName);
        payload.put("task_sub_type", taskSubType);
        payload.put("task_params", new JSONObject(taskParams));
        payload.put("resolved_params", new JSONObject(taskParams));
        if (taskUuid != null) {
            payload.put("task_uuid", taskUuid);
        }
        return payload.toJSONString();
    }

    public String buildParamsSummary(String taskName, Map<String, Object> params) {
        StringBuilder sb = new StringBuilder();
        sb.append(taskName);
        if (params != null && !params.isEmpty()) {
            sb.append(" | ");
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Object> entry : params.entrySet()) {
                parts.add(entry.getKey() + "=" + entry.getValue());
            }
            sb.append(String.join(", ", parts));
        }
        String summary = sb.toString();
        if (summary.length() > 500) {
            return summary.substring(0, 500);
        }
        return summary;
    }

    public int getIntValue(Object value, int defaultValue) {
        if (value == null) return defaultValue;
        if (value instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 将直接提交的 index_quote 叶子任务按显式代码清单继续拆批；其他任务保持原样。 */
    private List<LeafTask> splitExplicitIndexCodeBatches(LeafTask normalized) {
        int batchSize = readIndexBatchSize(normalized.taskParams);
        List<List<String>> batches = explicitIndexCodeBatches(normalized.taskName, normalized.taskParams, batchSize);
        if (batches == null) {
            return List.of(normalized);
        }
        List<LeafTask> result = new ArrayList<>();
        for (List<String> codes : batches) {
            LeafTask leaf = new LeafTask();
            leaf.taskUuid = normalized.taskUuid;
            leaf.taskName = normalized.taskName;
            leaf.taskSubType = normalized.taskSubType;
            leaf.taskParams = new LinkedHashMap<>(normalized.taskParams);
            applyExplicitIndexCodeBatch(leaf.taskParams, codes, batchSize);
            result.add(leaf);
        }
        return result;
    }

    /**
     * 显式清单优先于本地位置切片。清单只决定批次内容，不再被 index_offset/index_count_limit 截断；
     * 每批大小仍由 index_batch_limit 控制。
     */
    private List<List<String>> explicitIndexCodeBatches(String taskName, Map<String, Object> baseParams, int batchSize) {
        if (!"index_quote".equals(taskName)) {
            return null;
        }
        List<String> codes = TsCodeListParser.normalize(baseParams.get("ts_codes"));
        if (codes == null) {
            return null;
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("index_batch_limit 必须大于 0");
        }
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < codes.size(); from += batchSize) {
            int to = Math.min(codes.size(), from + batchSize);
            batches.add(List.copyOf(codes.subList(from, to)));
        }
        return batches;
    }

    private void applyExplicitIndexCodeBatch(Map<String, Object> params, List<String> codes, int batchSize) {
        params.put("ts_codes", String.join(",", codes));
        params.put("index_batch_limit", batchSize);
        params.remove("index_count_limit");
    }

    /**
     * task_sets 中与「本地指数每批条数」对应的参数：{@code index_batch_limit}；
     * 兼容旧字段 {@code index_limit} 以及与 TuShare 分页同名的 {@code limit}（旧 YAML）。
     */
    private int readIndexBatchSize(Map<String, Object> baseParams) {
        return getIntValue(baseParams.get("index_batch_limit"),
                getIntValue(baseParams.get("index_limit"),
                        getIntValue(baseParams.get("limit"), 5000)));
    }

    /**
     * task_sets 中与「本地场外基金每批条数」对应的参数：{@code fund_batch_limit}；
     * 不兼容 {@code limit}，因为 {@code limit} 在 fund_portfolio 中表示每个 TuShare 请求的返回上限。
     */
    private int readFundBatchSize(Map<String, Object> baseParams) {
        int batchSize = getIntValue(baseParams.get("fund_batch_limit"),
                getIntValue(baseParams.get("fund_limit"), 100));
        if (batchSize <= 0) {
            throw new IllegalArgumentException("fund_batch_limit 必须大于 0");
        }
        return batchSize;
    }

    /**
     * task_sets 中与「本地 ETF 每批条数」对应的参数：{@code etf_batch_limit}；
     * 不兼容 {@code limit}，因为 {@code limit} 在 etf_adj 中表示每个 TuShare 请求的返回上限。
     */
    private int readEtfBatchSize(Map<String, Object> baseParams) {
        int batchSize = getIntValue(baseParams.get("etf_batch_limit"),
                getIntValue(baseParams.get("etf_limit"), 100));
        if (batchSize <= 0) {
            throw new IllegalArgumentException("etf_batch_limit 必须大于 0");
        }
        return batchSize;
    }

    public String getString(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? null : value.toString().trim();
    }

    private int maxLeafTasks() {
        try {
            int configured = adminFetchConfig.current().maxLeafTasks();
            return configured > 0 ? configured : 5000;
        } catch (Exception e) {
            return 5000;
        }
    }

    private static void addError(List<FetchParamValidationError> errors, FetchParamValidationError error, int maxErrors) {
        if (errors == null || error == null) {
            return;
        }
        if (errors.size() >= maxErrors) {
            return;
        }
        if (!errors.contains(error)) {
            errors.add(error);
        }
    }

    // ==================== 内部类 ====================

    public static class LeafTask {
        public String taskUuid;
        public String taskName;
        public int taskSubType;
        public Map<String, Object> taskParams;
        public String sourceKind;
        public int sourceIndex;
        public String sourceScope;
        public String taskSetMode;
        public String paramsSummary;
        public String inputParams;
        public String dispatchPayload;
    }
}
