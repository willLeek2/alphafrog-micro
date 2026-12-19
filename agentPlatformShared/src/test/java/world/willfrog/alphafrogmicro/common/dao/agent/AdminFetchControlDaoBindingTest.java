package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTaskEvent;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 平台 01 抓取任务控制面数据访问接口的 host-only 绑定测试（不连数据库）。
 * <p>
 * 本仓库这些 DAO 全部是 MyBatis 注解 SQL、没有 XML 映射文件；注解 SQL 的拼错、
 * {@code @ResultMap} 引用顺序错误、动态脚本的 OGNL 参数名写错，只有在真正调用时才报错。
 * 这里用 MyBatis 自己的 {@link Configuration#addMapper(Class)} 解析全部 5 个 DAO，
 * 校验：每个接口方法都有对应 MappedStatement、动态 SQL 能用参数生成 BoundSql、
 * 结果映射覆盖 v1.7 新增列、关键状态条件 SQL 形状正确。
 * </p>
 */
class AdminFetchControlDaoBindingTest {

    private Configuration configuration;

    @BeforeEach
    void setUp() {
        configuration = new Configuration();
        configuration.addMapper(AdminFetchJobDao.class);
        configuration.addMapper(AdminFetchTaskDao.class);
        configuration.addMapper(AdminFetchAttemptDao.class);
        configuration.addMapper(AdminFetchTaskEventDao.class);
        configuration.addMapper(AdminIdempotencyDao.class);
    }

    @Test
    void everyDaoMethodHasMappedStatementAndBuildsBoundSql() {
        for (Class<?> mapper : mapperClasses()) {
            for (Method method : mapper.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge()) {
                    continue;
                }
                String statementId = mapper.getName() + "." + method.getName();
                assertThat(configuration.hasStatement(statementId))
                        .as("方法必须有对应的 MyBatis 语句: " + statementId)
                        .isTrue();
                MappedStatement statement = configuration.getMappedStatement(statementId);
                Object parameterObject = parameterObjectFor(method);
                assertThatCode(() -> {
                    BoundSql boundSql = statement.getBoundSql(parameterObject);
                    assertThat(boundSql.getSql()).isNotBlank();
                }).as("动态 SQL 必须能用示例参数生成 BoundSql: " + statementId)
                        .doesNotThrowAnyException();
            }
        }
    }

    @Test
    void adminFetchJobResultMapCoversV17Columns() {
        Set<String> properties = resultMapProperties(
                configuration.getMappedStatement(AdminFetchJobDao.class.getName() + ".getByJobUuid"));
        assertThat(properties).contains(
                "id", "jobUuid", "mode", "label", "status", "requestedSpec", "normalizedSpec",
                "expandedTaskCount", "pendingCount", "runningCount", "successCount", "failureCount",
                "createdBy", "createdAt", "updatedAt", "finishedAt", "executionOptions",
                "cancelledCount", "timeoutCount", "cancelRequestedAt", "cancelMode", "cancelRequestedBy",
                "stopReason", "stopTrigger", "consecutiveFailures", "totalFailures", "stoppedAt",
                "previewLimit");

        // 锁行查询复用同一 ResultMap，读取结果不会丢新列
        Set<String> forUpdateProperties = resultMapProperties(
                configuration.getMappedStatement(AdminFetchJobDao.class.getName() + ".getByJobUuidForUpdate"));
        assertThat(forUpdateProperties).contains("cancelledCount", "previewLimit", "stopReason", "cancelRequestedAt");
    }

    @Test
    void adminFetchAttemptResultMapCoversAllColumns() {
        Set<String> properties = resultMapProperties(
                configuration.getMappedStatement(AdminFetchAttemptDao.class.getName() + ".getByAttemptUuid"));
        assertThat(properties).contains(
                "id", "attemptUuid", "taskUuid", "jobUuid", "attemptNo", "status",
                "startedAt", "finishedAt", "fetchedItemsCount", "message", "completionStatus",
                "heartbeatAt", "errorCategory", "errorSummary", "errorDataSource", "errorApi",
                "requestParamsSummary", "upstreamErrorCode", "upstreamErrorMessage", "errorOccurredAt",
                "suspectDefinition", "nextRetryAt", "createdAt", "updatedAt");
    }

    @Test
    void adminFetchTaskEventResultMapCoversAllColumns() {
        Set<String> properties = resultMapProperties(
                configuration.getMappedStatement(AdminFetchTaskEventDao.class.getName() + ".getByEventId"));
        assertThat(properties).contains(
                "id", "eventId", "jobUuid", "taskUuid", "attemptNo", "eventType", "payload", "actor", "createdAt");
    }

    @Test
    void adminFetchTaskResultMapCoversTaskColumns() {
        Set<String> properties = resultMapProperties(
                configuration.getMappedStatement(AdminFetchTaskDao.class.getName() + ".getByTaskUuid"));
        assertThat(properties).contains(
                "id", "taskUuid", "templateKey", "taskName", "taskSubType", "status", "fetchedItemsCount",
                "message", "paramsSummary", "inputParams", "dispatchPayload", "createdBy", "createdAt",
                "updatedAt", "finishedAt", "retryOfTaskUuid", "jobUuid", "sourceKind", "sourceIndex",
                "taskSetMode");
    }

    @Test
    void adminIdempotencyResultMapCoversAllColumns() {
        Set<String> properties = resultMapProperties(
                configuration.getMappedStatement(AdminIdempotencyDao.class.getName() + ".findByKey"));
        assertThat(properties).contains(
                "id", "operatorId", "action", "targetId", "idempotencyKey", "requestHash",
                "status", "responseJson", "createdAt", "updatedAt");
    }

    @Test
    void jobTransitionSqlShapes() {
        Map<String, Object> params = new HashMap<>();
        params.put("jobUuid", "job-1");
        params.put("updatedAt", OffsetDateTime.now());
        params.put("cancelMode", "FORCE");
        params.put("cancelRequestedBy", "admin");
        params.put("cancelRequestedAt", OffsetDateTime.now());
        params.put("stopTrigger", "CONSECUTIVE");
        params.put("consecutiveFailures", 5);
        params.put("totalFailures", 5);
        params.put("stoppedAt", OffsetDateTime.now());
        params.put("pendingCount", 1);
        params.put("runningCount", 2);
        params.put("successCount", 3);
        params.put("failureCount", 4);
        params.put("cancelledCount", 5);
        params.put("timeoutCount", 6);
        params.put("status", null);
        params.put("finishedAt", null);

        assertThat(sql(AdminFetchJobDao.class, "getByJobUuidForUpdate", params))
                .contains("FOR UPDATE").contains("WHERE job_uuid = ?");
        assertThat(sql(AdminFetchJobDao.class, "markRunningIfPending", params))
                .contains("SET status = 'RUNNING'").contains("AND status = 'PENDING'");
        assertThat(sql(AdminFetchJobDao.class, "updateCounters", params))
                .contains("cancelled_count = ?").contains("timeout_count = ?")
                .contains("status = COALESCE(CAST(? AS VARCHAR), status)")
                .contains("AND status NOT IN ('SUCCESS', 'FAILURE', 'PARTIAL_SUCCESS', 'CANCELLED', 'TIMEOUT')");
        assertThat(sql(AdminFetchJobDao.class, "requestCancel", params))
                .contains("SET status = 'CANCELLING'")
                .contains("AND status IN ('PENDING', 'RUNNING', 'CANCELLING')")
                .contains("COALESCE(cancel_requested_at");
        assertThat(sql(AdminFetchJobDao.class, "updateCancelMode", params))
                .contains("SET cancel_mode = ?");
        assertThat(sql(AdminFetchJobDao.class, "markStoppedByFailureThreshold", params))
                .contains("stop_reason = 'FAILURE_THRESHOLD'")
                .contains("cancel_mode = 'GRACEFUL'")
                .contains("cancel_requested_by = COALESCE(cancel_requested_by, 'SYSTEM')")
                .contains("AND status IN ('PENDING', 'RUNNING')");
        assertThat(sql(AdminFetchJobDao.class, "incrementFailureCounters", params))
                .contains("total_failures = total_failures + 1")
                .contains("consecutive_failures = consecutive_failures + 1");
        assertThat(sql(AdminFetchJobDao.class, "resetConsecutiveFailures", params))
                .contains("consecutive_failures = 0");
        assertThat(sql(AdminFetchJobDao.class, "countActiveByCreatedBy", params))
                .contains("created_by = ?")
                .contains("status IN ('PENDING', 'RUNNING', 'CANCELLING')");
        assertThat(sql(AdminFetchJobDao.class, "reactivateJob", params))
                .contains("SET status = 'RUNNING'")
                .contains("finished_at = NULL")
                .contains("AND status IN ('SUCCESS', 'FAILURE', 'PARTIAL_SUCCESS', 'CANCELLED', 'TIMEOUT')");
    }

    @Test
    void listByStatusesHandlesEmptyAndNonEmptyLists() {
        Map<String, Object> nonEmpty = new HashMap<>();
        nonEmpty.put("statuses", List.of("PENDING", "RUNNING"));
        nonEmpty.put("limit", 10);
        String sql = sql(AdminFetchJobDao.class, "listByStatuses", nonEmpty);
        assertThat(sql).contains("status IN").contains("(?").contains("LIMIT ?");

        Map<String, Object> empty = new HashMap<>();
        empty.put("statuses", List.of());
        empty.put("limit", 10);
        assertThat(sql(AdminFetchJobDao.class, "listByStatuses", empty))
                .contains("1 = 0").doesNotContain("status IN");
    }

    @Test
    void taskDaoConditionalTransitionSqlShapes() {
        Map<String, Object> params = new HashMap<>();
        params.put("taskUuid", "task-1");
        params.put("status", "SUCCESS");
        params.put("fetchedItemsCount", 12);
        params.put("message", null);
        params.put("updatedAt", OffsetDateTime.now());
        params.put("finishedAt", OffsetDateTime.now());
        params.put("expectedStatuses", List.of("PENDING", "RUNNING", "CANCELLING"));
        params.put("statuses", List.of("PENDING", "RUNNING"));
        params.put("jobUuid", "job-1");
        params.put("afterId", 100L);
        params.put("limit", 500);

        assertThat(sql(AdminFetchTaskDao.class, "getByTaskUuidForUpdate", params))
                .contains("FOR UPDATE");
        assertThat(sql(AdminFetchTaskDao.class, "markRunningIfPending", params))
                .contains("SET status = 'RUNNING'").contains("AND status = 'PENDING'");
        String conditional = sql(AdminFetchTaskDao.class, "updateStatusConditional", params);
        assertThat(conditional).contains("SET status = ?")
                .contains("AND status IN").doesNotContain("message =").doesNotContain("finished_at =");
        String terminal = sql(AdminFetchTaskDao.class, "updateTerminalStatus", params);
        assertThat(terminal).contains("fetched_items_count = ?")
                .contains("message = COALESCE(CAST(? AS TEXT), message)")
                .contains("AND status IN").contains("finished_at = ?");
        assertThat(sql(AdminFetchTaskDao.class, "resetToPending", params))
                .contains("SET status = 'PENDING'").contains("AND status IN ('RUNNING', 'CANCELLING')");
        assertThat(sql(AdminFetchTaskDao.class, "listPendingByJobUuidAfterId", params))
                .contains("status = 'PENDING'").contains("id > ?").contains("ORDER BY id ASC LIMIT ?");
        assertThat(sql(AdminFetchTaskDao.class, "listByJobUuidAndStatuses", params))
                .contains("job_uuid = ?").contains("status IN");
        assertThat(sql(AdminFetchTaskDao.class, "countByJobUuidAndStatuses", params))
                .contains("COUNT(*)").contains("status IN");
        assertThat(sql(AdminFetchTaskDao.class, "listByStatusAndJobNotNull", params))
                .contains("job_uuid IS NOT NULL");
        assertThat(sql(AdminFetchTaskDao.class, "cancelTasksByJobUuid", params))
                .contains("SET status = 'CANCELLED'").contains("AND status IN ('PENDING', 'RUNNING')");
    }

    @Test
    void attemptDaoSqlShapes() {
        Map<String, Object> params = new HashMap<>();
        params.put("attemptUuid", "attempt-1");
        params.put("taskUuid", "task-1");
        params.put("jobUuid", "job-1");
        params.put("attemptNo", 2);
        params.put("status", "FAILURE");
        params.put("startedAt", OffsetDateTime.now());
        params.put("finishedAt", OffsetDateTime.now());
        params.put("updatedAt", OffsetDateTime.now());
        params.put("heartbeatAt", OffsetDateTime.now());
        params.put("cutoff", OffsetDateTime.now());
        params.put("now", OffsetDateTime.now());
        params.put("nextRetryAt", OffsetDateTime.now());
        params.put("limit", 200);
        params.put("expectedStatuses", List.of("RUNNING", "CANCELLING"));
        params.put("statuses", List.of("RUNNING", "CANCELLING"));
        params.put("fetchedItemsCount", null);
        params.put("message", "x");
        params.put("completionStatus", "NONE");
        params.put("errorCategory", "TRANSIENT_ERROR");
        params.put("errorSummary", "summary");
        params.put("errorDataSource", "tushare");
        params.put("errorApi", "daily");
        params.put("requestParamsSummary", "{}");
        params.put("upstreamErrorCode", "500");
        params.put("upstreamErrorMessage", "boom");
        params.put("errorOccurredAt", OffsetDateTime.now());
        params.put("suspectDefinition", null);

        assertThat(sql(AdminFetchAttemptDao.class, "markStarted", params))
                .contains("SET status = 'RUNNING'")
                .contains("WHERE attempt_uuid = ? AND status = 'PENDING'");
        assertThat(sql(AdminFetchAttemptDao.class, "updateHeartbeatIfRunning", params))
                .contains("AND status IN ('RUNNING', 'CANCELLING')");
        assertThat(sql(AdminFetchAttemptDao.class, "updateStatusConditional", params))
                .contains("SET status = ?").contains("AND status IN");
        String terminal = sql(AdminFetchAttemptDao.class, "markTerminal", params);
        assertThat(terminal)
                .contains("fetched_items_count = COALESCE(CAST(? AS INT), fetched_items_count)")
                .contains("suspect_definition = COALESCE(CAST(? AS BOOLEAN), suspect_definition)")
                .contains("message = ?")
                .contains("error_category = ?")
                .contains("AND status IN");
        assertThat(sql(AdminFetchAttemptDao.class, "setNextRetryAt", params))
                .contains("next_retry_at = ?").contains("AND status = 'FAILURE'");
        assertThat(sql(AdminFetchAttemptDao.class, "clearNextRetryAtIfSet", params))
                .contains("next_retry_at = NULL").contains("AND next_retry_at IS NOT NULL");
        assertThat(sql(AdminFetchAttemptDao.class, "listDueRetries", params))
                .contains("status = 'FAILURE'").contains("next_retry_at <= ?")
                .contains("ORDER BY next_retry_at ASC, id ASC LIMIT ?");
        assertThat(sql(AdminFetchAttemptDao.class, "listStaleRunning", params))
                .contains("status IN ('RUNNING', 'CANCELLING')")
                .contains("COALESCE(heartbeat_at, started_at, updated_at) < ?");
        assertThat(sql(AdminFetchAttemptDao.class, "listStalePending", params))
                .contains("status = 'PENDING'").contains("created_at < ?");
        assertThat(sql(AdminFetchAttemptDao.class, "listActiveByTaskUuid", params))
                .contains("status IN ('PENDING', 'RUNNING', 'CANCELLING')");
        assertThat(sql(AdminFetchAttemptDao.class, "listByJobUuidAndStatuses", params))
                .contains("job_uuid = ?").contains("status IN");
        assertThat(sql(AdminFetchAttemptDao.class, "findFirstFailureByJobUuid", params))
                .contains("COALESCE(finished_at, updated_at) ASC");
        assertThat(sql(AdminFetchAttemptDao.class, "findLatestFailureByJobUuid", params))
                .contains("COALESCE(finished_at, updated_at) DESC");
        assertThat(sql(AdminFetchAttemptDao.class, "deleteByJobUuid", params))
                .contains("WHERE job_uuid = ?");
        assertThat(sql(AdminFetchAttemptDao.class, "deleteByTaskUuid", params))
                .contains("WHERE task_uuid = ?");
    }

    @Test
    void eventAndIdempotencyDaoSqlShapes() {
        Map<String, Object> params = new HashMap<>();
        params.put("eventId", "event-1");
        params.put("jobUuid", "job-1");
        params.put("taskUuid", "task-1");
        params.put("attemptNo", 1);
        params.put("eventType", "STARTED");
        params.put("payload", "{\"attemptNo\":1}");
        params.put("actor", "admin");
        params.put("createdAt", OffsetDateTime.now());
        params.put("limit", 20);

        String insert = sql(AdminFetchTaskEventDao.class, "insert", params);
        assertThat(insert).contains("CAST(? AS jsonb)").contains("event_type");
        assertThat(sql(AdminFetchTaskEventDao.class, "listByTaskUuid", params))
                .contains("task_uuid = ?").contains("ORDER BY created_at DESC, id DESC LIMIT ?");
        assertThat(sql(AdminFetchTaskEventDao.class, "listByJobUuid", params))
                .contains("job_uuid = ?").contains("ORDER BY created_at DESC, id DESC LIMIT ?");
        assertThat(sql(AdminFetchTaskEventDao.class, "findLatestByJobUuidAndType", params))
                .contains("job_uuid = ?").contains("event_type = ?").contains("LIMIT 1");
        assertThat(sql(AdminFetchTaskEventDao.class, "deleteByJobUuid", params))
                .contains("WHERE job_uuid = ?");

        Map<String, Object> idem = new HashMap<>();
        idem.put("operatorId", "admin");
        idem.put("action", "FETCH_JOB_CREATE");
        idem.put("idempotencyKey", "key-1");
        idem.put("id", 7L);
        idem.put("targetId", "job-1");
        idem.put("status", "COMPLETED");
        idem.put("responseJson", "{}");
        String findByKey = sql(AdminIdempotencyDao.class, "findByKey", idem);
        assertThat(findByKey)
                .contains("operator_id = ?").contains("action = ?").contains("idempotency_key = ?")
                .doesNotContain("target_id").contains("ORDER BY id DESC LIMIT 1");
        assertThat(sql(AdminIdempotencyDao.class, "completePlaceholder", idem))
                .contains("target_id = ?").contains("WHERE id = ?");
        assertThat(sql(AdminIdempotencyDao.class, "deleteById", idem))
                .contains("DELETE FROM alphafrog_admin_idempotency WHERE id = ?");
        assertThat(sql(AdminIdempotencyDao.class, "findById", idem))
                .contains("WHERE id = ? LIMIT 1");
    }

    // ==================== 辅助方法 ====================

    private static List<Class<?>> mapperClasses() {
        return List.of(
                AdminFetchJobDao.class,
                AdminFetchTaskDao.class,
                AdminFetchAttemptDao.class,
                AdminFetchTaskEventDao.class,
                AdminIdempotencyDao.class);
    }

    private String sql(Class<?> mapper, String methodName, Map<String, Object> params) {
        for (Method method : mapper.getDeclaredMethods()) {
            if (method.getName().equals(methodName)) {
                MappedStatement statement = configuration.getMappedStatement(mapper.getName() + "." + methodName);
                if (method.getParameterCount() == 1 && method.getParameters()[0].getAnnotation(Param.class) == null
                        && mapper.equals(AdminFetchJobDao.class) && method.getParameterTypes()[0] == String.class) {
                    // 单参数无 @Param 方法（getByJobUuid / getByTaskUuid）不能按 Map 传
                    return statement.getBoundSql("x").getSql();
                }
                return statement.getBoundSql(params).getSql();
            }
        }
        throw new IllegalStateException("找不到方法: " + mapper.getSimpleName() + "." + methodName);
    }

    private static Object parameterObjectFor(Method method) {
        Parameter[] parameters = method.getParameters();
        boolean hasParamAnnotation = false;
        for (Parameter parameter : parameters) {
            if (parameter.getAnnotation(Param.class) != null) {
                hasParamAnnotation = true;
                break;
            }
        }
        if (hasParamAnnotation) {
            Map<String, Object> map = new HashMap<>();
            for (Parameter parameter : parameters) {
                Param annotation = parameter.getAnnotation(Param.class);
                if (annotation != null) {
                    map.put(annotation.value(), sampleValue(parameter.getType()));
                }
            }
            return map;
        }
        if (parameters.length == 1) {
            return sampleValue(parameters[0].getType());
        }
        return null;
    }

    private static Object sampleValue(Class<?> type) {
        if (type == String.class) {
            return "sample";
        }
        if (type == int.class || type == Integer.class) {
            return 1;
        }
        if (type == long.class || type == Long.class) {
            return 1L;
        }
        if (type == boolean.class || type == Boolean.class) {
            return true;
        }
        if (type == OffsetDateTime.class) {
            return OffsetDateTime.now();
        }
        if (List.class.isAssignableFrom(type)) {
            return new ArrayList<>(List.of("PENDING", "RUNNING"));
        }
        if (type == AdminFetchAttempt.class) {
            return new AdminFetchAttempt();
        }
        if (type == AdminFetchTaskEvent.class) {
            return new AdminFetchTaskEvent();
        }
        return null;
    }

    private static Set<String> resultMapProperties(MappedStatement statement) {
        Set<String> properties = new HashSet<>();
        for (ResultMap resultMap : statement.getResultMaps()) {
            for (ResultMapping mapping : resultMap.getResultMappings()) {
                if (mapping.getProperty() != null) {
                    properties.add(mapping.getProperty());
                }
            }
        }
        return properties;
    }
}
