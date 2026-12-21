package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskEventDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTaskEvent;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradeCalendarFetchByDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradeCalendarFetchService;
import world.willfrog.alphafrogmicro.frontend.config.TaskProducerRabbitConfig;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * admin 抓取任务服务（叶子任务级别）。
 *
 * <p>v1.7 起：
 * <ul>
 *   <li>{@code POST /admin/fetch-tasks} 保持旧 v1 兼容语义：不创建 attempt/事件，消息里只有旧的
 *       {@code task_uuid} 字段（不带 attempt_uuid 等新字段）；结果消息由
 *       {@link FetchControlService#recordAttemptResult} 的旧格式兼容分支按 taskUuid 条件更新；</li>
 *   <li>批量重试 {@code POST /admin/fetch-tasks:retry} 委托给 {@link FetchControlService#retryTasks}：
 *       在同一 task_uuid 下创建 attempt_no 递增的新尝试，不再新建任务行；</li>
 *   <li>列表/详情补充新模型字段（attempt 摘要、attempts 列表、resolvedParams、currentLease、recentEvents、errorDetail）。</li>
 * </ul>
 * </p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdminFetchTaskService {

    private final AdminFetchTaskDao adminFetchTaskDao;
    private final AdminFetchAttemptDao adminFetchAttemptDao;
    private final AdminFetchTaskEventDao adminFetchTaskEventDao;
    private final RabbitTemplate rabbitTemplate;
    private final FetchQueueService fetchQueueService;
    private final TaskProducerRabbitConfig taskProducerRabbitConfig;
    private final FetchControlService fetchControlService;
    private final FetchRedisStateService redisStateService;
    private final FetchAuditRecorder auditRecorder;
    private final FetchEventRecorder eventRecorder;
    private final PlatformTransactionManager transactionManager;

    @DubboReference
    private DomesticTradeCalendarFetchService domesticTradeCalendarFetchService;

    private static final ZoneId ZONE_SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int RECENT_EVENT_LIMIT = 20;

    // 允许的模板枚举（旧 v1 接口白名单，保持原样）
    private static final Set<String> VALID_TEMPLATES = Set.of(
            "stock_quote_range",
            "index_quote_trade_date",
            "index_quote_range",
            "index_weight_range",
            "fund_portfolio_range",
            "trade_calendar_range"
    );

    /**
     * 创建任务（v1 兼容，旧接口语义不变：不产生 attempt / 事件，消息不带 attempt_uuid 等新字段）。
     */
    @Transactional
    public AdminFetchTask createTask(String templateKey, Map<String, Object> inputParams, String createdBy) {
        if (!VALID_TEMPLATES.contains(templateKey)) {
            throw new IllegalArgumentException("Invalid templateKey: " + templateKey);
        }
        if (inputParams == null) {
            inputParams = new HashMap<>();
        }

        String taskUuid = UUID.randomUUID().toString();
        OffsetDateTime nowDateTime = OffsetDateTime.now();

        DispatchInfo dispatchInfo = buildDispatchInfo(templateKey, inputParams);
        String paramsSummary = buildParamsSummary(templateKey, inputParams);

        AdminFetchTask task = new AdminFetchTask();
        task.setTaskUuid(taskUuid);
        task.setTemplateKey(templateKey);
        task.setTaskName(dispatchInfo.taskName);
        task.setTaskSubType(dispatchInfo.taskSubType);
        task.setStatus("PENDING");
        task.setFetchedItemsCount(0);
        task.setParamsSummary(paramsSummary);
        task.setInputParams(JSONObject.toJSONString(inputParams));
        task.setDispatchPayload(dispatchInfo.dispatchPayload);
        task.setCreatedBy(createdBy);
        task.setCreatedAt(nowDateTime);
        task.setUpdatedAt(nowDateTime);

        adminFetchTaskDao.insert(task);

        // 审计调用点（平台 05 审计表未建，默认 no-op 实现；等平台 05 接入后替换实现）
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("templateKey", templateKey);
        auditDetail.put("taskName", dispatchInfo.taskName);
        auditDetail.put("taskSubType", dispatchInfo.taskSubType);
        auditRecorder.record(FetchAuditRecorder.ACTION_FETCH_TASK_CREATE, FetchAuditRecorder.TARGET_FETCH_TASK,
                taskUuid, createdBy == null ? "" : createdBy, auditDetail);

        dispatchTask(taskUuid, dispatchInfo, task);

        return task;
    }

    /**
     * 分页查询 + 概览。
     */
    public Map<String, Object> listTasks(String status, String templateKey, String taskUuid,
                                         String jobUuid, String taskName, Integer taskSubType, String sourceKind,
                                         String createdFrom, String createdTo, int page, int pageSize) {
        int offset = (page - 1) * pageSize;
        List<AdminFetchTask> items = adminFetchTaskDao.listByConditions(
                status, templateKey, taskUuid, jobUuid, taskName, taskSubType, sourceKind, createdFrom, createdTo, pageSize, offset);
        int total = adminFetchTaskDao.countByConditions(
                status, templateKey, taskUuid, jobUuid, taskName, taskSubType, sourceKind, createdFrom, createdTo);

        FetchQueueService.FetchQueueStats stats = fetchQueueService.getFetchQueueStats();
        int runningCount = adminFetchTaskDao.countRunning();

        OffsetDateTime todayStart = LocalDate.now(ZONE_SHANGHAI).atStartOfDay(ZONE_SHANGHAI).toOffsetDateTime();
        OffsetDateTime todayEnd = todayStart.plusDays(1);
        int successToday = adminFetchTaskDao.countTodayByStatus("SUCCESS", todayStart, todayEnd);
        int failureToday = adminFetchTaskDao.countTodayByStatus("FAILURE", todayStart, todayEnd);

        Map<String, Object> summary = new HashMap<>();
        summary.put("queuePending", stats.pending());
        summary.put("queueConsumers", stats.consumers());
        summary.put("runningCount", runningCount);
        summary.put("successToday", successToday);
        summary.put("failureToday", failureToday);

        Map<String, Object> result = new HashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        result.put("summary", summary);
        return result;
    }

    /**
     * 列表每项的新增摘要字段（可空）：attemptNo、completionStatus、leaseExpiresAt、heartbeatAt。
     */
    public Map<String, Object> taskSummaryExtras(AdminFetchTask task) {
        Map<String, Object> extras = new LinkedHashMap<>();
        extras.put("attemptNo", null);
        extras.put("completionStatus", null);
        extras.put("leaseExpiresAt", null);
        extras.put("heartbeatAt", null);
        if (task == null || task.getTaskUuid() == null) {
            return extras;
        }
        try {
            AdminFetchAttempt latest = adminFetchAttemptDao.getLatestByTaskUuid(task.getTaskUuid());
            if (latest != null) {
                extras.put("attemptNo", latest.getAttemptNo());
                extras.put("completionStatus", latest.getCompletionStatus());
                extras.put("heartbeatAt", formatDateTime(latest.getHeartbeatAt()));
            }
            FetchRedisStateService.LeaseReadResult leaseRead = redisStateService.readLease(task.getTaskUuid());
            if (leaseRead != null && leaseRead.available() && leaseRead.lease() != null) {
                FetchRedisStateService.LeaseInfo lease = leaseRead.lease();
                boolean matchesAttempt = latest == null || lease.attemptUuid() == null
                        || lease.attemptUuid().equals(latest.getAttemptUuid());
                if (matchesAttempt && lease.expiresAt() > System.currentTimeMillis()) {
                    extras.put("leaseExpiresAt", formatEpochMillis(lease.expiresAt()));
                }
            }
        } catch (Exception e) {
            log.debug("读取任务摘要扩展字段失败 taskUuid={}: {}", task.getTaskUuid(), e.getMessage());
        }
        return extras;
    }

    /**
     * 详情接口的新增字段：resolvedParams、attempts、currentLease、leaseExpiresAt、heartbeatAt、
     * recentEvents、errorDetail。
     */
    public Map<String, Object> taskDetailExtras(AdminFetchTask task) {
        Map<String, Object> extras = new LinkedHashMap<>();
        extras.put("resolvedParams", extractResolvedParams(task));
        List<AdminFetchAttempt> attempts = new ArrayList<>();
        if (task != null && task.getTaskUuid() != null) {
            try {
                List<AdminFetchAttempt> loaded = adminFetchAttemptDao.listByTaskUuid(task.getTaskUuid());
                if (loaded != null) {
                    attempts.addAll(loaded);
                }
            } catch (Exception e) {
                log.warn("读取任务尝试列表失败 taskUuid={}", task.getTaskUuid(), e);
            }
        }
        List<Map<String, Object>> attemptMaps = new ArrayList<>();
        for (AdminFetchAttempt a : attempts) {
            attemptMaps.add(convertAttemptToMap(a));
        }
        extras.put("attempts", attemptMaps);

        AdminFetchAttempt currentAttempt = attempts.isEmpty() ? null : attempts.get(attempts.size() - 1);
        extras.put("attemptNo", currentAttempt != null ? currentAttempt.getAttemptNo() : null);
        extras.put("completionStatus", currentAttempt != null ? currentAttempt.getCompletionStatus() : null);
        extras.put("heartbeatAt", currentAttempt != null ? formatDateTime(currentAttempt.getHeartbeatAt()) : null);

        // 当前租约（读 Redis）
        Map<String, Object> currentLease = null;
        String leaseExpiresAt = null;
        try {
            if (task != null && task.getTaskUuid() != null) {
                FetchRedisStateService.LeaseReadResult leaseRead = redisStateService.readLease(task.getTaskUuid());
                if (leaseRead != null && leaseRead.available() && leaseRead.lease() != null) {
                    FetchRedisStateService.LeaseInfo lease = leaseRead.lease();
                    boolean active = lease.expiresAt() > System.currentTimeMillis();
                    currentLease = new LinkedHashMap<>();
                    currentLease.put("instanceId", lease.instanceId());
                    currentLease.put("expiresAt", lease.expiresAt());
                    currentLease.put("attemptUuid", lease.attemptUuid());
                    currentLease.put("attemptNo", lease.attemptNo());
                    currentLease.put("active", active);
                    if (active) {
                        leaseExpiresAt = formatEpochMillis(lease.expiresAt());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("读取任务租约失败 taskUuid={}", task == null ? null : task.getTaskUuid(), e);
        }
        extras.put("currentLease", currentLease);
        extras.put("leaseExpiresAt", leaseExpiresAt);

        // 最近 20 条事件
        List<Map<String, Object>> eventMaps = new ArrayList<>();
        if (task != null && task.getTaskUuid() != null) {
            try {
                List<AdminFetchTaskEvent> events = adminFetchTaskEventDao.listByTaskUuid(task.getTaskUuid(), RECENT_EVENT_LIMIT);
                if (events != null) {
                    for (AdminFetchTaskEvent ev : events) {
                        Map<String, Object> em = new LinkedHashMap<>();
                        em.put("eventId", ev.getEventId());
                        em.put("eventType", ev.getEventType());
                        em.put("attemptNo", ev.getAttemptNo());
                        em.put("taskUuid", ev.getTaskUuid());
                        em.put("payload", parseJson(ev.getPayload()));
                        em.put("actor", ev.getActor());
                        em.put("createdAt", formatDateTime(ev.getCreatedAt()));
                        eventMaps.add(em);
                    }
                }
            } catch (Exception e) {
                log.warn("读取任务事件列表失败 taskUuid={}", task.getTaskUuid(), e);
            }
        }
        extras.put("recentEvents", eventMaps);

        // errorDetail：最近一次失败尝试的错误详情（没有则 null）
        Map<String, Object> errorDetail = null;
        for (int i = attempts.size() - 1; i >= 0; i--) {
            AdminFetchAttempt a = attempts.get(i);
            if (a.getErrorCategory() != null || a.getErrorSummary() != null) {
                errorDetail = convertErrorDetail(a);
                break;
            }
        }
        extras.put("errorDetail", errorDetail);
        return extras;
    }

    /**
     * 详情（返回任务持久化实体）。
     */
    public AdminFetchTask getTaskDetail(String taskUuid) {
        return adminFetchTaskDao.getByTaskUuid(taskUuid);
    }

    /**
     * 批量重试（委托控制服务：同一任务下创建新尝试；不再新建任务行）。
     */
    public List<Map<String, Object>> retryTasks(List<String> taskUuids, String operator) {
        return fetchControlService.retryTasks(taskUuids, operator);
    }

    // ==================== 旧方法保留（供遗留调用；全部改为带原状态条件的更新） ====================

    public void markRunning(String taskUuid) {
        adminFetchTaskDao.markRunningIfPending(taskUuid, OffsetDateTime.now());
    }

    /**
     * 旧 v1 trade_calendar 异步回调：条件更新任务为成功；只有条件更新影响 1 行才写事件（job_uuid 允许为 null）。
     */
    public void markSuccess(String taskUuid, int fetchedItemsCount) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            OffsetDateTime now = OffsetDateTime.now();
            AdminFetchTask snapshot = adminFetchTaskDao.getByTaskUuid(taskUuid);
            int rows = adminFetchTaskDao.updateTerminalStatus(taskUuid, FetchStatuses.SUCCESS, fetchedItemsCount, null,
                    now, now, FetchStatuses.NON_TERMINAL);
            if (rows == 1 && snapshot != null) {
                String jobUuid = snapshot.getJobUuid();
                Map<String, Object> completedPayload = new LinkedHashMap<>();
                completedPayload.put("fetchedItemsCount", fetchedItemsCount);
                eventRecorder.record(jobUuid, taskUuid, null,
                        world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType.COMPLETED,
                        completedPayload, null);
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("from", snapshot.getStatus());
                sc.put("to", FetchStatuses.SUCCESS);
                eventRecorder.record(jobUuid, taskUuid, null,
                        world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType.STATUS_CHANGED, sc, null);
            }
        });
    }

    /**
     * 旧 v1 trade_calendar 异步回调：条件更新任务为失败；只有条件更新影响 1 行才写事件，且与更新在同一事务。
     */
    public void markFailure(String taskUuid, int fetchedItemsCount, String message) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            OffsetDateTime now = OffsetDateTime.now();
            AdminFetchTask snapshot = adminFetchTaskDao.getByTaskUuid(taskUuid);
            int rows = adminFetchTaskDao.updateTerminalStatus(taskUuid, FetchStatuses.FAILURE, fetchedItemsCount, message,
                    now, now, FetchStatuses.NON_TERMINAL);
            if (rows == 1 && snapshot != null) {
                String jobUuid = snapshot.getJobUuid();
                Map<String, Object> failedPayload = new LinkedHashMap<>();
                failedPayload.put("fetchedItemsCount", fetchedItemsCount);
                failedPayload.put("message", message);
                eventRecorder.record(jobUuid, taskUuid, null,
                        world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType.FAILED, failedPayload, null);
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("from", snapshot.getStatus());
                sc.put("to", FetchStatuses.FAILURE);
                eventRecorder.record(jobUuid, taskUuid, null,
                        world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType.STATUS_CHANGED, sc, null);
            }
        });
    }

    // ==================== 私有方法（旧 v1 创建/派发逻辑，保持旧行为） ====================

    private Map<String, Object> convertAttemptToMap(AdminFetchAttempt a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("attemptUuid", a.getAttemptUuid());
        m.put("attemptNo", a.getAttemptNo());
        m.put("status", a.getStatus());
        m.put("startedAt", formatDateTime(a.getStartedAt()));
        m.put("finishedAt", formatDateTime(a.getFinishedAt()));
        m.put("fetchedItemsCount", a.getFetchedItemsCount());
        m.put("message", a.getMessage());
        m.put("completionStatus", a.getCompletionStatus());
        m.put("heartbeatAt", formatDateTime(a.getHeartbeatAt()));
        m.put("errorDetail", convertErrorDetail(a));
        m.put("nextRetryAt", formatDateTime(a.getNextRetryAt()));
        m.put("createdAt", formatDateTime(a.getCreatedAt()));
        m.put("updatedAt", formatDateTime(a.getUpdatedAt()));
        return m;
    }

    private Map<String, Object> convertErrorDetail(AdminFetchAttempt a) {
        boolean anyError = a.getErrorCategory() != null || a.getErrorSummary() != null
                || a.getErrorDataSource() != null || a.getErrorApi() != null
                || a.getRequestParamsSummary() != null || a.getUpstreamErrorCode() != null
                || a.getUpstreamErrorMessage() != null || a.getErrorOccurredAt() != null;
        if (!anyError) {
            return null;
        }
        Map<String, Object> ed = new LinkedHashMap<>();
        ed.put("errorCategory", a.getErrorCategory());
        ed.put("errorSummary", a.getErrorSummary());
        ed.put("dataSource", a.getErrorDataSource());
        ed.put("apiName", a.getErrorApi());
        ed.put("requestParamsSummary", a.getRequestParamsSummary());
        ed.put("upstreamErrorCode", a.getUpstreamErrorCode());
        ed.put("upstreamErrorMessage", a.getUpstreamErrorMessage());
        ed.put("occurredAt", formatDateTime(a.getErrorOccurredAt()));
        ed.put("attemptNo", a.getAttemptNo());
        ed.put("suspectDefinition", a.getSuspectDefinition());
        return ed;
    }

    @SuppressWarnings("unchecked")
    private Object extractResolvedParams(AdminFetchTask task) {
        if (task == null || task.getDispatchPayload() == null || task.getDispatchPayload().isBlank()) {
            return null;
        }
        try {
            JSONObject payload = JSON.parseObject(task.getDispatchPayload());
            if (payload == null) {
                return null;
            }
            Object resolved = payload.get("resolved_params");
            if (resolved instanceof Map<?, ?>) {
                return resolved;
            }
            Object tp = payload.get("task_params");
            if (tp instanceof Map<?, ?>) {
                return tp;
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private DispatchInfo buildDispatchInfo(String templateKey, Map<String, Object> inputParams) {
        DispatchInfo info = new DispatchInfo();
        JSONObject params = new JSONObject();
        int offset = getIntParam(inputParams, "offset", 0);
        int limit = getIntParam(inputParams, "limit", 10);

        switch (templateKey) {
            case "stock_quote_range" -> {
                info.taskName = "stock_quote";
                info.taskSubType = 1;
                long startTs = parseDateToTimestamp(getStringParam(inputParams, "startDate"));
                long endTs = parseDateToTimestamp(getStringParam(inputParams, "endDate"));
                params.put("start_date_timestamp", startTs);
                params.put("end_date_timestamp", endTs);
            }
            case "index_quote_trade_date" -> {
                info.taskName = "index_quote";
                info.taskSubType = 1;
                String startDate = getStringParam(inputParams, "startDate");
                String endDate = getStringParam(inputParams, "endDate");
                long tradeDateTs = parseDateToTimestamp(startDate != null ? startDate : endDate);
                params.put("trade_date_timestamp", tradeDateTs);
            }
            case "index_quote_range" -> {
                info.taskName = "index_quote";
                info.taskSubType = 2;
                long startTs = parseDateToTimestamp(getStringParam(inputParams, "startDate"));
                long endTs = parseDateToTimestamp(getStringParam(inputParams, "endDate"));
                params.put("start_date_timestamp", startTs);
                params.put("end_date_timestamp", endTs);
            }
            case "index_weight_range" -> {
                info.taskName = "index_weight";
                info.taskSubType = 1;
                long startTs = parseDateToTimestamp(getStringParam(inputParams, "startDate"));
                long endTs = parseDateToTimestamp(getStringParam(inputParams, "endDate"));
                params.put("start_date_timestamp", startTs);
                params.put("end_date_timestamp", endTs);
            }
            case "fund_portfolio_range" -> {
                info.taskName = "fund_portfolio";
                info.taskSubType = 1;
                long startTs = parseDateToTimestamp(getStringParam(inputParams, "startDate"));
                long endTs = parseDateToTimestamp(getStringParam(inputParams, "endDate"));
                params.put("start_date_timestamp", startTs);
                params.put("end_date_timestamp", endTs);
            }
            case "trade_calendar_range" -> {
                info.taskName = "trade_calendar";
                info.taskSubType = 1;
                info.isTradeCalendar = true;
                long startTs = parseDateToTimestamp(getStringParam(inputParams, "startDate"));
                long endTs = parseDateToTimestamp(getStringParam(inputParams, "endDate"));
                params.put("start_date_timestamp", startTs);
                params.put("end_date_timestamp", endTs);
            }
            default -> throw new IllegalArgumentException("Unsupported templateKey: " + templateKey);
        }

        params.put("offset", offset);
        params.put("limit", limit);

        JSONObject payload = new JSONObject();
        payload.put("task_type", "fetch");
        payload.put("task_name", info.taskName);
        payload.put("task_sub_type", info.taskSubType);
        payload.put("task_params", params);

        info.dispatchPayload = payload.toJSONString();
        return info;
    }

    private void dispatchTask(String taskUuid, DispatchInfo dispatchInfo, AdminFetchTask taskRecord) {
        if (dispatchInfo.isTradeCalendar) {
            JSONObject params = JSONObject.parseObject(dispatchInfo.dispatchPayload)
                    .getJSONObject("task_params");
            long startDateTimestamp = params.getLongValue("start_date_timestamp");
            long endDateTimestamp = params.getLongValue("end_date_timestamp");
            int offset = params.getIntValue("offset");
            int limit = params.getIntValue("limit");

            DomesticTradeCalendarFetchByDateRangeRequest request =
                    DomesticTradeCalendarFetchByDateRangeRequest.newBuilder()
                            .setStartDate(startDateTimestamp)
                            .setEndDate(endDateTimestamp)
                            .setOffset(offset)
                            .setLimit(limit)
                            .build();

            var future = domesticTradeCalendarFetchService.fetchDomesticTradeCalendarByDateRangeAsync(request);
            // 旧 v1 保持 PENDING 直到结果回调到达（由回调里的终态条件更新推进）；不再发送后立刻标 RUNNING

            future.whenComplete((response, ex) -> {
                if (ex != null) {
                    log.error("Admin fetch task failed taskUuid={} taskName=trade_calendar", taskUuid, ex);
                    markFailure(taskUuid, -1, ex.getMessage());
                    return;
                }
                int fetchedItemsCount = response.getFetchedItemsCount();
                if ("success".equalsIgnoreCase(response.getStatus())) {
                    markSuccess(taskUuid, fetchedItemsCount);
                } else {
                    markFailure(taskUuid, fetchedItemsCount, response.getStatus());
                }
            });
        } else {
            JSONObject payload = JSONObject.parseObject(dispatchInfo.dispatchPayload);
            payload.put("task_uuid", taskUuid);

            try {
                rabbitTemplate.convertAndSend(
                        TaskProducerRabbitConfig.FETCH_EXCHANGE,
                        taskProducerRabbitConfig.fetchTaskRoutingKey(),
                        payload.toJSONString()
                );
                // 旧 v1 保持 PENDING 直到结果消息到达（结果监听器的旧格式兼容分支再按条件更新推进）
            } catch (Exception e) {
                log.error("Failed to send admin fetch task to rabbitmq taskUuid={}", taskUuid, e);
                OffsetDateTime now = OffsetDateTime.now();
                adminFetchTaskDao.updateTerminalStatus(taskUuid, FetchStatuses.FAILURE, -1, e.getMessage(),
                        now, now, FetchStatuses.NON_TERMINAL);
                throw new RuntimeException("Failed to dispatch task", e);
            }
        }
    }

    private String buildParamsSummary(String templateKey, Map<String, Object> inputParams) {
        StringBuilder sb = new StringBuilder();
        String startDate = getStringParam(inputParams, "startDate");
        String endDate = getStringParam(inputParams, "endDate");
        int offset = getIntParam(inputParams, "offset", 0);
        int limit = getIntParam(inputParams, "limit", 10);

        if (startDate != null && endDate != null) {
            if (startDate.equals(endDate)) {
                sb.append(startDate);
            } else {
                sb.append(startDate).append(" ~ ").append(endDate);
            }
        } else if (startDate != null) {
            sb.append(startDate);
        } else if (endDate != null) {
            sb.append(endDate);
        }

        if (!sb.isEmpty()) {
            sb.append(", ");
        }
        sb.append("offset=").append(offset).append(", limit=").append(limit);
        return sb.toString();
    }

    private long parseDateToTimestamp(String dateStr) {
        if (dateStr == null || dateStr.isBlank()) {
            throw new IllegalArgumentException("Date parameter is required");
        }
        LocalDate date = LocalDate.parse(dateStr);
        return date.atStartOfDay(ZONE_SHANGHAI).toInstant().toEpochMilli();
    }

    private String getStringParam(Map<String, Object> params, String key) {
        Object value = params.get(key);
        return value == null ? null : value.toString();
    }

    private int getIntParam(Map<String, Object> params, String key, int defaultValue) {
        Object value = params.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private String formatDateTime(OffsetDateTime dt) {
        return dt == null ? null : dt.toString();
    }

    private String formatEpochMillis(long millis) {
        return OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis), ZONE_SHANGHAI).toString();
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

    private static class DispatchInfo {
        String taskName;
        int taskSubType;
        String dispatchPayload;
        boolean isTradeCalendar;
    }
}
