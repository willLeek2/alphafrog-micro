package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskEventDao;
import world.willfrog.alphafrogmicro.common.dao.agent.FetchAdvisoryLockDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTaskEvent;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchJobExpansionService.LeafTask;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchJobMeta.TaskVariantMeta;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * admin 抓取任务批次（Job）服务：目录、预览、幂等创建、查询、取消/删除/重试入口。
 *
 * <p>v1.7 起本类只做「接口编排 + 查询视图」：创建时在同一事务里完成幂等占位记录完成、参数校验展开、
 * 配额检查、批次与任务落库、审计调用，事务提交后再触发 {@link FetchControlService#dispatchJobAsync}；
 * 取消、删除、人工重试、状态流转、重试/阈值/租约恢复都在 {@link FetchControlService}。</p>
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AdminFetchJobService {

    private final AdminFetchJobDao adminFetchJobDao;
    private final FetchAdvisoryLockDao fetchAdvisoryLockDao;
    private final AdminFetchTaskDao adminFetchTaskDao;
    private final AdminFetchAttemptDao adminFetchAttemptDao;
    private final AdminFetchTaskEventDao adminFetchTaskEventDao;
    private final AdminFetchJobExpansionService expansionService;
    private final AdminFetchJobPreviewService previewService;
    private final FetchIdempotencyService idempotencyService;
    private final FetchExecutionOptionsService executionOptionsService;
    private final FetchControlService fetchControlService;
    private final FetchRedisStateService redisStateService;
    private final FetchQueueService fetchQueueService;
    private final FetchAuditRecorder auditRecorder;
    private final AdminFetchConfig adminFetchConfig;

    private static final ZoneId ZONE_SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> VALID_MODES = Set.of("tasks", "task_sets", "fetch_info", "all");
    private static final int DEFAULT_PREVIEW_LIMIT = 20;

    // ==================== Catalog ====================

    public Map<String, Object> buildCatalog() {
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("taskCatalog", buildTaskCatalog());
        catalog.put("taskSetCatalog", buildTaskSetCatalog());
        catalog.put("fetchInfoCatalog", buildFetchInfoCatalog());
        catalog.put("quickPresets", buildQuickPresets());
        return catalog;
    }

    private List<Map<String, Object>> buildTaskCatalog() {
        return buildCatalogFromMetas(AdminFetchJobMeta.getVariantMetas(), "taskSubType");
    }

    private List<Map<String, Object>> buildTaskSetCatalog() {
        return buildCatalogFromMetas(AdminFetchJobMeta.getTaskSetVariantMetas(), "taskSetSubType");
    }

    private List<Map<String, Object>> buildCatalogFromMetas(List<TaskVariantMeta> metas, String subTypeKey) {
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, List<TaskVariantMeta>> grouped = new LinkedHashMap<>();
        for (TaskVariantMeta vm : metas) {
            grouped.computeIfAbsent(vm.taskName(), k -> new ArrayList<>()).add(vm);
        }
        for (Map.Entry<String, List<TaskVariantMeta>> entry : grouped.entrySet()) {
            Map<String, Object> taskMap = new LinkedHashMap<>();
            taskMap.put("taskName", entry.getKey());
            taskMap.put("label", AdminFetchJobMeta.taskLabel(entry.getKey()));
            List<Map<String, Object>> variants = new ArrayList<>();
            for (TaskVariantMeta vm : entry.getValue()) {
                variants.add(convertVariantMetaToMap(vm, subTypeKey));
            }
            taskMap.put("variants", variants);
            result.add(taskMap);
        }
        return result;
    }

    private Map<String, Object> convertVariantMetaToMap(TaskVariantMeta vm, String subTypeKey) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(subTypeKey, vm.taskSubType());
        map.put("label", vm.label());
        map.put("description", vm.description());
        map.put("allowedTaskSetModes", vm.allowedTaskSetModes());
        if (vm.expandStrategy() != null) {
            map.put("expandStrategy", vm.expandStrategy());
        }
        if (vm.expandParam() != null) {
            map.put("expandParam", vm.expandParam());
        }
        List<Map<String, Object>> fieldMaps = new ArrayList<>();
        for (AdminFetchJobMeta.FieldMeta f : vm.fields()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("name", f.name());
            fm.put("label", f.label());
            fm.put("inputType", f.inputType());
            fm.put("defaultValue", f.defaultValue());
            fm.put("description", f.description());
            fm.put("required", f.required());
            fm.put("effectiveWhen", convertConditionToMap(f.effectiveWhen()));
            fm.put("requiredWhen", convertConditionToMap(f.requiredWhen()));
            fm.put("ignoredWhen", convertConditionToMap(f.ignoredWhen()));
            if (f.min() != null) {
                fm.put("min", f.min());
            }
            if (f.max() != null) {
                fm.put("max", f.max());
            }
            if (f.choices() != null && !f.choices().isEmpty()) {
                fm.put("choices", f.choices());
            }
            if (f.fixed() != null) {
                fm.put("fixed", f.fixed());
            }
            if (f.fixedValue() != null) {
                fm.put("fixedValue", f.fixedValue());
            }
            if (f.conflictsWith() != null && !f.conflictsWith().isEmpty()) {
                fm.put("conflictsWith", f.conflictsWith());
            }
            if (f.dependsOn() != null && !f.dependsOn().isEmpty()) {
                fm.put("dependsOn", f.dependsOn());
            }
            if (f.validation() != null) {
                Map<String, Object> vmMap = new LinkedHashMap<>();
                vmMap.put("min", f.validation().min());
                vmMap.put("max", f.validation().max());
                vmMap.put("nonZero", f.validation().nonZero());
                vmMap.put("pattern", f.validation().pattern());
                fm.put("validation", vmMap);
            }
            fieldMaps.add(fm);
        }
        map.put("fields", fieldMaps);
        map.put("executionSummary", vm.executionSummaryTemplate());
        return map;
    }

    private Object convertConditionToMap(AdminFetchJobMeta.RuleCondition condition) {
        if (condition instanceof AdminFetchJobMeta.RuleCondition.Always) {
            return "ALWAYS";
        }
        if (condition instanceof AdminFetchJobMeta.RuleCondition.Never) {
            return "NEVER";
        }
        if (condition instanceof AdminFetchJobMeta.RuleCondition.PathIn pathIn) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("operator", "in");
            m.put("path", pathIn.path());
            m.put("values", pathIn.values());
            return m;
        }
        if (condition instanceof AdminFetchJobMeta.RuleCondition.PathEquals pathEquals) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("operator", "equals");
            m.put("path", pathEquals.path());
            m.put("value", pathEquals.value());
            return m;
        }
        if (condition instanceof AdminFetchJobMeta.RuleCondition.And and) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("operator", "and");
            m.put("conditions", and.conditions().stream().map(this::convertConditionToMap).toList());
            return m;
        }
        if (condition instanceof AdminFetchJobMeta.RuleCondition.Or or) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("operator", "or");
            m.put("conditions", or.conditions().stream().map(this::convertConditionToMap).toList());
            return m;
        }
        return null;
    }

    private Map<String, Object> buildFetchInfoCatalog() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("fund", Map.of("label", "基金信息", "defaultMarket", "E"));
        map.put("stock", Map.of("label", "股票信息", "defaultMarket", "E"));
        map.put("index", Map.of("label", "指数信息", "defaultMarket", "E"));
        return map;
    }

    private List<Map<String, Object>> buildQuickPresets() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(preset("stock_quote_range", "股票行情范围", "task_sets",
                List.of(Map.of("task_name", "stock_quote", "task_set_sub_type", 4, "task_set_mode", "date_range_with_offsets",
                        "task_params", Map.of("limit", 6000), "date_range", Map.of("start_date", "", "end_date", ""), "offset_range", Map.of("start", 0, "end", 10000, "step", 6000)))));
        list.add(preset("index_quote_trade_date", "指数行情单日", "tasks",
                List.of(Map.of("task_name", "index_quote", "task_sub_type", 1, "task_params", Map.of("trade_date", "", "index_offset", 0, "index_batch_limit", 5000)))));
        list.add(preset("index_quote_range", "指数行情范围", "task_sets",
                List.of(Map.of("task_name", "index_quote", "task_set_sub_type", 3, "task_set_mode", "date_range_with_index_batches",
                        "task_params", Map.of("index_offset", 0, "index_batch_limit", 5000, "index_count_limit", 5000), "date_range", Map.of("start_date", "", "end_date", "")))));
        list.add(preset("index_weight_range", "指数权重范围", "task_sets",
                List.of(Map.of("task_name", "index_weight", "task_set_sub_type", 2, "task_set_mode", "date_range_with_index_batches",
                        "task_params", Map.of("index_offset", 0, "index_batch_limit", 5000, "index_count_limit", 5000), "date_range", Map.of("start_date", "", "end_date", "")))));
        list.add(preset("index_weight_range_direct", "指数权重范围（直接分页）", "task_sets",
                List.of(Map.of("task_name", "index_weight", "task_set_sub_type", 3, "task_set_mode", "date_range_with_api_offsets",
                        "task_params", Map.of("offset", 0, "limit", 2000, "task_count", 5), "date_range", Map.of("start_date", "", "end_date", "")))));
        list.add(preset("fund_portfolio_range", "基金持仓范围", "task_sets",
                List.of(Map.of("task_name", "fund_portfolio", "task_set_sub_type", 4, "task_set_mode", "date_range_with_fund_batches",
                        "task_params", Map.of("fund_offset", 0, "fund_batch_limit", 100, "fund_count_limit", 100, "limit", 5000),
                        "date_range", Map.of("start_date", "", "end_date", "")))));
        list.add(preset("trade_calendar_range", "交易日历范围", "task_sets",
                List.of(Map.of("task_name", "trade_calendar", "task_set_sub_type", 1, "task_set_mode", "date_range_with_offsets",
                        "task_params", Map.of("limit", 5000), "date_range", Map.of("start_date", "", "end_date", ""), "offset_range", Map.of("start", 0, "end", 10000, "step", 5000)))));
        return list;
    }

    private Map<String, Object> preset(String key, String label, String mode, List<Map<String, Object>> items) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("key", key);
        map.put("label", label);
        map.put("mode", mode);
        if ("tasks".equals(mode)) {
            map.put("tasks", items);
        } else {
            map.put("task_sets", items);
        }
        return map;
    }

    // ==================== Preview ====================

    public Map<String, Object> previewJob(Map<String, Object> body) {
        return previewService.previewJob(body);
    }

    // ==================== Job 创建（幂等） ====================

    /** 创建回调里回填给外层的元信息（事务提交后触发派发用）。 */
    private static final class CreateMeta {
        int workerThreads;
        int taskIntervalMs;
    }

    /**
     * 幂等创建批次：同一个操作人 + FETCH_JOB_CREATE + 同一个 Idempotency-Key 且请求体内容相同，
     * 重复请求返回首次保存的响应（带 idempotentReplay=true），不重复创建、不重复派发。
     */
    public Map<String, Object> createJob(Map<String, Object> body, String createdBy,
                                         String operatorId, String idempotencyKey) {
        if (body == null) {
            throw FetchApiException.badRequest("INVALID_PARAM", "请求体不能为空");
        }
        String key = FetchIdempotencyService.validateKeyHeader(idempotencyKey);
        String operator = (operatorId == null || operatorId.isBlank()) ? createdBy : operatorId;
        String requestHash = FetchIdempotencyService.requestHash(body);
        CreateMeta meta = new CreateMeta();
        FetchIdempotencyService.IdempotencyResult result = idempotencyService.execute(
                operator, FetchControlService.IDEM_ACTION_FETCH_JOB_CREATE, key, requestHash,
                placeholderId -> createJobInTx(body, createdBy, operator, meta));
        if (!result.replay() && result.targetId() != null) {
            // 事务已提交（幂等占位记录已完成、任务已落库），再触发异步派发
            try {
                fetchControlService.dispatchJobAsync(result.targetId(), meta.workerThreads, meta.taskIntervalMs);
            } catch (Exception e) {
                // 派发启动失败不影响创建结果：后台 PENDING 补偿扫描会继续派发剩余 PENDING 任务
                log.error("创建批次后启动异步派发失败 jobUuid={}，将由 PENDING 补偿扫描接管", result.targetId(), e);
            }
        }
        return result.response();
    }

    private FetchIdempotencyService.CreateOutcome createJobInTx(Map<String, Object> body, String createdBy,
                                                                String operatorId, CreateMeta meta) {
        String mode = expansionService.getString(body, "mode");
        if (mode == null || !VALID_MODES.contains(mode)) {
            throw FetchApiException.badRequest("INVALID_PARAM", "mode 必须是 tasks / task_sets / fetch_info / all 之一");
        }
        String label = expansionService.getString(body, "label");
        if (label == null) {
            label = "";
        }

        FetchExecutionOptionsService.ValidationResult optionsResult = executionOptionsService.validate(body);
        if (!optionsResult.valid()) {
            StringBuilder sb = new StringBuilder();
            for (FetchExecutionOptionsService.OptionError oe : optionsResult.errors()) {
                if (!sb.isEmpty()) {
                    sb.append("；");
                }
                sb.append(oe.message());
            }
            throw FetchApiException.badRequest("INVALID_EXECUTION_OPTIONS", sb.toString());
        }
        Map<String, Object> executionOptions = optionsResult.values();
        int workerThreads = intValue(executionOptions.get("workerThreads"), adminFetchConfig.current().workerThreads());
        int taskIntervalMs = intValue(executionOptions.get("taskIntervalMs"), adminFetchConfig.current().taskIntervalMs());
        meta.workerThreads = workerThreads;
        meta.taskIntervalMs = taskIntervalMs;

        List<LeafTask> leafTasks;
        List<FetchParamValidationError> paramErrors = new ArrayList<>();
        try {
            leafTasks = expansionService.expandJobBodyCollectingErrors(body, mode, paramErrors);
        } catch (FetchParamValidationException e) {
            throw FetchApiException.badRequest("INVALID_PARAM", FetchParamValidationException.joinMessagesStatic(e.getErrors()));
        } catch (IllegalArgumentException e) {
            throw FetchApiException.badRequest("INVALID_PARAM", e.getMessage());
        }
        if (!paramErrors.isEmpty()) {
            throw FetchApiException.badRequest("INVALID_PARAM", FetchParamValidationException.joinMessagesStatic(paramErrors));
        }
        if (leafTasks.isEmpty()) {
            throw FetchApiException.badRequest("INVALID_PARAM",
                    "没有可执行的任务，请检查请求体中的 tasks / task_sets / fetch_info 配置");
        }
        AdminFetchSettings settings = adminFetchConfig.current();
        int maxLeafTasks = Math.max(1, settings.maxLeafTasks());
        if (leafTasks.size() > maxLeafTasks) {
            throw FetchApiException.badRequest("INVALID_PARAM",
                    "展开后的叶子任务数超过上限 " + maxLeafTasks + "，当前 " + leafTasks.size());
        }

        // 用户配额严格串行化：同一管理员并发提交不同幂等键的请求时，不能同时通过配额检查。
        // 固定加锁顺序：FetchIdempotencyService 已先在同一个事务里拿到幂等键咨询锁，
        // 这里再获取按管理员（createdBy）的配额咨询锁；所有创建路径都按「幂等键锁 → 配额锁」顺序，
        // 不会出现两个事务互相等待对方的锁而死锁。事务提交/回滚后两把锁自动释放。
        fetchAdvisoryLockDao.acquireXactLock(FetchAdvisoryLockKeys.QUOTA_NAMESPACE,
                FetchAdvisoryLockKeys.quotaKey(createdBy));
        // 配额口径：只要批次里还有 PENDING/RUNNING/CANCELLING 的任务，这个批次就算占用一个名额
        // （终态批次里人工重试重新排队的任务同样占名额，不能靠重试绕过上限）。
        int activeJobs = adminFetchJobDao.countActiveByCreatedBy(createdBy);
        int quotaLimit = Math.max(1, settings.userRunningJobLimit());
        if (activeJobs >= quotaLimit) {
            throw FetchApiException.tooManyRequests("QUOTA_EXCEEDED",
                    "当前活跃批次数 " + activeJobs + " 已达到用户上限 " + quotaLimit + "，请等待现有批次结束后再创建");
        }

        String jobUuid = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now();
        int previewLimit = Math.max(1, settings.previewLimit());

        AdminFetchJob job = new AdminFetchJob();
        job.setJobUuid(jobUuid);
        job.setMode(mode);
        job.setLabel(label);
        job.setStatus(FetchStatuses.PENDING);
        job.setRequestedSpec(JSONObject.toJSONString(body));
        job.setNormalizedSpec(buildNormalizedSpec(body, leafTasks));
        job.setExpandedTaskCount(leafTasks.size());
        job.setPendingCount(leafTasks.size());
        job.setRunningCount(0);
        job.setSuccessCount(0);
        job.setFailureCount(0);
        job.setCancelledCount(0);
        job.setTimeoutCount(0);
        job.setConsecutiveFailures(0);
        job.setTotalFailures(0);
        job.setPreviewLimit(previewLimit);
        job.setCreatedBy(createdBy);
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        job.setExecutionOptions(JSONObject.toJSONString(executionOptions));
        adminFetchJobDao.insert(job);

        List<Map<String, Object>> preview = new ArrayList<>();
        for (LeafTask leaf : leafTasks) {
            String taskUuid = UUID.randomUUID().toString();
            leaf.taskUuid = taskUuid;
            leaf.dispatchPayload = expansionService.buildDispatchPayload(taskUuid, leaf.taskName, leaf.taskSubType, leaf.taskParams);

            AdminFetchTask task = new AdminFetchTask();
            task.setTaskUuid(taskUuid);
            task.setJobUuid(jobUuid);
            task.setTemplateKey(leaf.taskName);
            task.setTaskName(leaf.taskName);
            task.setTaskSubType(leaf.taskSubType);
            task.setStatus(FetchStatuses.PENDING);
            task.setSourceKind(leaf.sourceKind);
            task.setSourceIndex(leaf.sourceIndex);
            task.setTaskSetMode(leaf.taskSetMode);
            task.setParamsSummary(leaf.paramsSummary);
            task.setInputParams(leaf.inputParams);
            task.setDispatchPayload(leaf.dispatchPayload);
            task.setCreatedBy(createdBy);
            task.setCreatedAt(now);
            task.setUpdatedAt(now);
            adminFetchTaskDao.insert(task);

            if (preview.size() < previewLimit) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("taskUuid", taskUuid);
                p.put("taskName", leaf.taskName);
                p.put("taskSubType", leaf.taskSubType);
                p.put("status", FetchStatuses.PENDING);
                preview.add(p);
            }
        }

        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("mode", mode);
        auditDetail.put("label", label);
        auditDetail.put("expandedTaskCount", leafTasks.size());
        auditDetail.put("workerThreads", workerThreads);
        auditDetail.put("taskIntervalMs", taskIntervalMs);
        auditRecorder.record(FetchAuditRecorder.ACTION_FETCH_JOB_CREATE, FetchAuditRecorder.TARGET_FETCH_JOB,
                jobUuid, operatorId, auditDetail);

        Map<String, Object> jobMap = convertJobToMap(job);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("job", jobMap);
        result.put("jobUuid", jobUuid);
        result.put("itemsPreview", preview);
        result.put("executionOptions", executionOptions);
        result.put("orchestrationMode", "SERVER_ASYNC");
        result.put("message", "Job creation request received and is being processed.");
        return new FetchIdempotencyService.CreateOutcome(jobUuid, result);
    }

    private String buildNormalizedSpec(Map<String, Object> body, List<LeafTask> leafTasks) {
        Map<String, Object> spec = new LinkedHashMap<>(body);
        spec.put("expanded_task_count", leafTasks.size());
        List<Map<String, Object>> expanded = new ArrayList<>();
        for (LeafTask leaf : leafTasks) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("task_name", leaf.taskName);
            m.put("task_sub_type", leaf.taskSubType);
            m.put("source_kind", leaf.sourceKind);
            m.put("source_index", leaf.sourceIndex);
            m.put("task_set_mode", leaf.taskSetMode);
            m.put("task_params", leaf.taskParams);
            expanded.add(m);
        }
        spec.put("expanded_tasks", expanded);
        return JSONObject.toJSONString(spec);
    }

    // ==================== 查询 ====================

    public Map<String, Object> getJobStatusSummary(String jobUuid) {
        AdminFetchJob job = adminFetchJobDao.getByJobUuid(jobUuid);
        if (job == null) {
            return null;
        }
        List<Map<String, Object>> rows = adminFetchTaskDao.countStatusGroupByJobUuid(jobUuid);
        int pendingCount = 0;
        int runningCount = 0;
        int cancellingCount = 0;
        int successCount = 0;
        int failureCount = 0;
        int cancelledCount = 0;
        int timeoutCount = 0;
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                String status = row.get("status") instanceof String s ? s.toUpperCase() : "";
                Number count = row.get("count") instanceof Number n ? n : 0;
                int c = count.intValue();
                switch (status) {
                    case "PENDING" -> pendingCount = c;
                    case "RUNNING" -> runningCount = c;
                    case "CANCELLING" -> cancellingCount = c;
                    case "SUCCESS" -> successCount = c;
                    case "FAILURE" -> failureCount = c;
                    case "CANCELLED" -> cancelledCount = c;
                    case "TIMEOUT" -> timeoutCount = c;
                    default -> {
                        // 忽略未知状态
                    }
                }
            }
        }
        int expandedTaskCount = pendingCount + runningCount + cancellingCount + successCount
                + failureCount + cancelledCount + timeoutCount;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jobUuid", jobUuid);
        result.put("status", job.getStatus());
        result.put("expandedTaskCount", expandedTaskCount);
        result.put("pendingCount", pendingCount);
        result.put("runningCount", runningCount);
        result.put("cancellingCount", cancellingCount);
        result.put("successCount", successCount);
        result.put("failureCount", failureCount);
        result.put("cancelledCount", cancelledCount);
        result.put("timeoutCount", timeoutCount);
        result.put("cancelMode", job.getCancelMode());
        result.put("stopReason", job.getStopReason());
        result.put("stopTrigger", job.getStopTrigger());
        result.put("consecutiveFailures", job.getConsecutiveFailures());
        result.put("totalFailures", job.getTotalFailures());
        result.put("updatedAt", formatDateTime(job.getUpdatedAt()));
        result.put("finishedAt", formatDateTime(job.getFinishedAt()));
        return result;
    }

    public Map<String, Object> listJobs(String status, String mode, String jobUuid,
                                        String createdFrom, String createdTo, int page, int pageSize) {
        int offset = (page - 1) * pageSize;
        List<AdminFetchJob> items = adminFetchJobDao.listByConditions(
                status, mode, jobUuid, createdFrom, createdTo, pageSize, offset);
        int total = adminFetchJobDao.countByConditions(status, mode, jobUuid, createdFrom, createdTo);

        FetchQueueService.FetchQueueStats queueStats = null;
        try {
            queueStats = fetchQueueService.getFetchQueueStats();
        } catch (Exception e) {
            log.warn("Failed to get fetch queue stats", e);
        }
        int runningJobs = adminFetchJobDao.countRunning();
        int runningTasks = adminFetchTaskDao.countRunning();
        int cancellingJobs = 0;
        try {
            cancellingJobs = adminFetchJobDao.countByStatus(FetchStatuses.CANCELLING);
        } catch (Exception e) {
            log.warn("Failed to count cancelling jobs", e);
        }
        int runningLeases = 0;
        try {
            runningLeases = redisStateService.countActiveLeases();
        } catch (Exception e) {
            log.warn("Failed to count active leases", e);
        }

        OffsetDateTime todayStart = LocalDate.now(ZONE_SHANGHAI).atStartOfDay(ZONE_SHANGHAI).toOffsetDateTime();
        OffsetDateTime todayEnd = todayStart.plusDays(1);
        int successToday = adminFetchJobDao.countTodayByStatus("SUCCESS", todayStart, todayEnd)
                + adminFetchJobDao.countTodayByStatus("PARTIAL_SUCCESS", todayStart, todayEnd);
        int failureToday = adminFetchJobDao.countTodayByStatus("FAILURE", todayStart, todayEnd);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("queuePending", queueStats != null ? queueStats.pending() : 0);
        summary.put("queueConsumers", queueStats != null ? queueStats.consumers() : 0);
        summary.put("runningJobs", runningJobs);
        summary.put("runningTasks", runningTasks);
        summary.put("cancellingJobs", cancellingJobs);
        summary.put("runningLeases", runningLeases);
        summary.put("successToday", successToday);
        summary.put("failureToday", failureToday);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items.stream().map(this::convertJobToMap).toList());
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        result.put("summary", summary);
        return result;
    }

    public Map<String, Object> getJobDetail(String jobUuid) {
        AdminFetchJob job = adminFetchJobDao.getByJobUuid(jobUuid);
        if (job == null) {
            return null;
        }
        Map<String, Object> map = convertJobToMap(job);
        map.put("requestedSpec", parseJson(job.getRequestedSpec()));
        map.put("normalizedSpec", parseJson(job.getNormalizedSpec()));
        map.put("executionOptions", parseJson(job.getExecutionOptions()));
        map.put("cancelRequestedAt", formatDateTime(job.getCancelRequestedAt()));
        map.put("stoppedAt", formatDateTime(job.getStoppedAt()));

        int pending = adminFetchTaskDao.countByJobUuidAndStatus(jobUuid, FetchStatuses.PENDING);
        int running = adminFetchTaskDao.countByJobUuidAndStatus(jobUuid, FetchStatuses.RUNNING);
        int cancelling = adminFetchTaskDao.countByJobUuidAndStatus(jobUuid, FetchStatuses.CANCELLING);
        int success = adminFetchTaskDao.countByJobUuidAndStatus(jobUuid, FetchStatuses.SUCCESS);
        int failure = adminFetchTaskDao.countByJobUuidAndStatus(jobUuid, FetchStatuses.FAILURE);
        int cancelled = adminFetchTaskDao.countByJobUuidAndStatus(jobUuid, FetchStatuses.CANCELLED);
        int timeout = adminFetchTaskDao.countByJobUuidAndStatus(jobUuid, FetchStatuses.TIMEOUT);
        Map<String, Object> expansionSummary = new LinkedHashMap<>();
        expansionSummary.put("pending", pending);
        expansionSummary.put("running", running);
        expansionSummary.put("cancelling", cancelling);
        expansionSummary.put("success", success);
        expansionSummary.put("failure", failure);
        expansionSummary.put("cancelled", cancelled);
        expansionSummary.put("timeout", timeout);
        map.put("expansionSummary", expansionSummary);
        map.put("cancellingCount", cancelling);
        map.put("cancelledCount", cancelled);
        map.put("timeoutCount", timeout);

        // 失败阈值停止时第一条/最后一条失败摘要：来自批次级 STOPPED_BY_FAILURE_THRESHOLD 事件
        String firstErrorSummary = null;
        String lastErrorSummary = null;
        try {
            AdminFetchTaskEvent stopEvent = adminFetchTaskEventDao.findLatestByJobUuidAndType(
                    jobUuid, FetchTaskEventType.STOPPED_BY_FAILURE_THRESHOLD.name());
            if (stopEvent != null && stopEvent.getPayload() != null) {
                JSONObject p = JSON.parseObject(stopEvent.getPayload());
                if (p != null) {
                    firstErrorSummary = p.getString("firstErrorSummary");
                    lastErrorSummary = p.getString("lastErrorSummary");
                }
            }
        } catch (Exception e) {
            log.warn("Failed to load stop event payload jobUuid={}", jobUuid, e);
        }
        map.put("firstErrorSummary", firstErrorSummary);
        map.put("lastErrorSummary", lastErrorSummary);
        map.put("consecutiveFailures", job.getConsecutiveFailures() != null ? job.getConsecutiveFailures() : 0);
        map.put("totalFailures", job.getTotalFailures() != null ? job.getTotalFailures() : 0);

        int workerThreads = executionOptionsService.workerThreads(job);
        int taskIntervalMs = executionOptionsService.taskIntervalMs(job);
        Map<String, Object> dispatchStats = new LinkedHashMap<>();
        int expanded = job.getExpandedTaskCount() != null ? job.getExpandedTaskCount() : (pending + running + cancelling + success + failure + cancelled + timeout);
        dispatchStats.put("dispatchedCount", Math.max(0, expanded - pending));
        dispatchStats.put("pendingDispatchCount", pending);
        dispatchStats.put("workerThreads", workerThreads);
        dispatchStats.put("taskIntervalMs", taskIntervalMs);
        FetchExecutionOptionsService.Limits limits = executionOptionsService.limitsFromJob(job);
        dispatchStats.put("limits", executionOptionsService.toLimitsPayload(limits));
        map.put("dispatchStats", dispatchStats);
        map.put("orchestrationNote", "当前由服务端异步派发，页面关闭不影响任务继续运行");

        int previewLimit = job.getPreviewLimit() != null && job.getPreviewLimit() > 0
                ? job.getPreviewLimit() : DEFAULT_PREVIEW_LIMIT;
        List<AdminFetchTask> previewTasks = adminFetchTaskDao.listByJobUuid(jobUuid, previewLimit, 0);
        List<Map<String, Object>> previewMaps = new ArrayList<>();
        if (previewTasks != null) {
            for (AdminFetchTask task : previewTasks) {
                previewMaps.add(convertTaskToPreviewMap(task));
            }
        }
        map.put("previewLimit", previewLimit);
        map.put("tasksPreview", previewMaps);
        return map;
    }

    // ==================== 取消 / 删除 / 重试（委托给控制服务） ====================

    public Map<String, Object> cancelJob(String jobUuid, Map<String, Object> body, String actor) {
        return fetchControlService.cancelJob(jobUuid, body, actor);
    }

    public void deleteJob(String jobUuid, String operator) {
        fetchControlService.deleteJob(jobUuid, operator);
    }

    public Map<String, Object> retryJobFailures(String jobUuid, String operator) {
        return fetchControlService.retryJobFailures(jobUuid, operator);
    }

    // ==================== 转换工具 ====================

    private Map<String, Object> convertJobToMap(AdminFetchJob job) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("jobUuid", job.getJobUuid());
        map.put("label", job.getLabel());
        map.put("mode", job.getMode());
        map.put("status", job.getStatus());
        map.put("expandedTaskCount", job.getExpandedTaskCount());
        map.put("pendingCount", job.getPendingCount());
        map.put("runningCount", job.getRunningCount());
        map.put("successCount", job.getSuccessCount());
        map.put("failureCount", job.getFailureCount());
        map.put("cancelledCount", job.getCancelledCount() != null ? job.getCancelledCount() : 0);
        map.put("timeoutCount", job.getTimeoutCount() != null ? job.getTimeoutCount() : 0);
        map.put("cancelMode", job.getCancelMode());
        map.put("cancelRequestedBy", job.getCancelRequestedBy());
        map.put("stopReason", job.getStopReason());
        map.put("stopTrigger", job.getStopTrigger());
        map.put("stoppedAt", formatDateTime(job.getStoppedAt()));
        map.put("createdBy", job.getCreatedBy());
        map.put("createdAt", formatDateTime(job.getCreatedAt()));
        map.put("updatedAt", formatDateTime(job.getUpdatedAt()));
        map.put("finishedAt", formatDateTime(job.getFinishedAt()));
        return map;
    }

    private Map<String, Object> convertTaskToPreviewMap(AdminFetchTask task) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskUuid", task.getTaskUuid());
        map.put("taskName", task.getTaskName());
        map.put("taskSubType", task.getTaskSubType());
        map.put("status", task.getStatus());
        map.put("sourceKind", task.getSourceKind());
        map.put("sourceIndex", task.getSourceIndex());
        map.put("taskSetMode", task.getTaskSetMode());
        map.put("createdAt", formatDateTime(task.getCreatedAt()));
        map.put("finishedAt", formatDateTime(task.getFinishedAt()));
        map.put("fetchedItemsCount", task.getFetchedItemsCount());
        map.put("message", task.getMessage());
        try {
            AdminFetchAttempt latest = adminFetchAttemptDao.getLatestByTaskUuid(task.getTaskUuid());
            if (latest != null) {
                map.put("attemptNo", latest.getAttemptNo());
                map.put("completionStatus", latest.getCompletionStatus());
                map.put("heartbeatAt", formatDateTime(latest.getHeartbeatAt()));
                map.put("errorSummary", latest.getErrorSummary());
                map.put("errorCategory", latest.getErrorCategory());
            } else {
                map.put("attemptNo", null);
                map.put("completionStatus", null);
                map.put("heartbeatAt", null);
            }
            FetchRedisStateService.LeaseReadResult leaseRead = redisStateService.readLease(task.getTaskUuid());
            long leaseExpiresAtMillis = 0L;
            if (leaseRead != null && leaseRead.available() && leaseRead.lease() != null
                    && (latest == null || leaseRead.lease().attemptUuid() == null
                    || leaseRead.lease().attemptUuid().equals(latest.getAttemptUuid()))) {
                leaseExpiresAtMillis = leaseRead.lease().expiresAt();
            }
            map.put("leaseExpiresAt", leaseExpiresAtMillis > 0
                    ? formatDateTime(OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(leaseExpiresAtMillis), ZONE_SHANGHAI))
                    : null);
        } catch (Exception e) {
            log.debug("Failed to enrich tasksPreview item taskUuid={}: {}", task.getTaskUuid(), e.getMessage());
        }
        return map;
    }

    private static int intValue(Object value, int defaultValue) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(value.toString().trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private String formatDateTime(OffsetDateTime dateTime) {
        if (dateTime == null) {
            return null;
        }
        return dateTime.toString();
    }

    private Object parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.parseObject(json);
        } catch (Exception e) {
            return json;
        }
    }
}
