package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTaskEvent;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
        configuration.addMapper(FetchAdvisoryLockDao.class);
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
                "suspectDefinition", "nextRetryAt", "dispatchedAt", "createdAt", "updatedAt");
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
                .contains("consecutive_failures = consecutive_failures + 1")
                .contains("AND status IN ('PENDING', 'RUNNING', 'CANCELLING')");
        assertThat(sql(AdminFetchJobDao.class, "resetConsecutiveFailures", params))
                .contains("consecutive_failures = 0");
        // v1.7 平台 01 阻塞项 2：配额占用改成按任务表判断（批次下还有 PENDING/RUNNING/CANCELLING 任务就算占用一个名额），
        // 不再看批次自身状态，这样终态批次被人工重试、任务重新排队时仍然计入配额，任务全部结束后自动释放。
        String quotaSql = sql(AdminFetchJobDao.class, "countActiveByCreatedBy", params);
        assertThat(quotaSql)
                .contains("created_by = ?")
                .contains("EXISTS (SELECT 1 FROM alphafrog_admin_fetch_task t")
                .contains("t.job_uuid = j.job_uuid")
                .contains("t.status IN ('PENDING', 'RUNNING', 'CANCELLING')")
                .doesNotContain("j.status IN");
        assertThat(sql(AdminFetchJobDao.class, "updateTerminalCounters", params))
                .contains("pending_count = ?")
                .contains("running_count = ?")
                .contains("success_count = ?")
                .contains("failure_count = ?")
                .contains("cancelled_count = ?")
                .contains("timeout_count = ?")
                .contains("updated_at = ?")
                .doesNotContain("status =")
                .doesNotContain("finished_at")
                .doesNotContain("stop_")
                .doesNotContain("cancel_")
                .contains("AND status IN ('SUCCESS', 'FAILURE', 'PARTIAL_SUCCESS', 'CANCELLED', 'TIMEOUT')");
        // reactivateJob 已删除：终态批次不能被改回 RUNNING
        assertThat(AdminFetchJobDao.class.getDeclaredMethods())
                .extracting(Method::getName)
                .doesNotContain("reactivateJob");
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
        // 阻塞项 2：人工重试把任务改回 PENDING 时必须同时清空上一次的 finished_at
        assertThat(sql(AdminFetchTaskDao.class, "updateStatusAndClearFinishedAt", params))
                .contains("SET status = ?")
                .contains("finished_at = NULL")
                .contains("updated_at = ?")
                .contains("AND status IN");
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
        params.put("dispatchedAt", OffsetDateTime.now());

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
        // 阻塞项 1：批次维度并发/间隔统计和到期重试共用同一套额度
        // dispatched_at 为 NULL 的人工重试 PENDING 尝试尚未派发，不计入活跃数、不参与间隔、不算派发超时
        assertThat(sql(AdminFetchAttemptDao.class, "countActiveByJobUuid", params))
                .contains("COUNT(*)")
                .contains("alphafrog_admin_fetch_task t")
                .contains("t.job_uuid = ?")
                .contains("a.status IN ('RUNNING', 'CANCELLING')")
                .contains("a.status = 'PENDING' AND a.dispatched_at IS NOT NULL");
        assertThat(sql(AdminFetchAttemptDao.class, "findLatestDispatchAtByJobUuid", params))
                .contains("MAX(a.dispatched_at)")
                .contains("t.job_uuid = ?")
                .contains("a.dispatched_at IS NOT NULL");
        assertThat(sql(AdminFetchAttemptDao.class, "markDispatched", params))
                .contains("SET dispatched_at = ?")
                .contains("updated_at = ?")
                .contains("status = 'PENDING'")
                .contains("dispatched_at IS NULL");
        assertThat(sql(AdminFetchAttemptDao.class, "listPendingUndispatchedByJobUuid", params))
                .contains("t.job_uuid = ?")
                .contains("a.status = 'PENDING'")
                .contains("a.dispatched_at IS NULL")
                .contains("ORDER BY a.created_at ASC, a.id ASC LIMIT ?");
        assertThat(sql(AdminFetchAttemptDao.class, "listPendingUndispatchedJobUuids", params))
                .contains("DISTINCT")
                .contains("a.status = 'PENDING'")
                .contains("a.dispatched_at IS NULL")
                .contains("LIMIT ?");
        assertThat(sql(AdminFetchAttemptDao.class, "listDueRetriesByJobUuid", params))
                .contains("status = 'FAILURE'")
                .contains("next_retry_at IS NOT NULL")
                .contains("next_retry_at <= ?")
                .contains("t.job_uuid = ?")
                .contains("ORDER BY")
                .contains("LIMIT ?");
        assertThat(sql(AdminFetchAttemptDao.class, "listStaleRunning", params))
                .contains("status IN ('RUNNING', 'CANCELLING')")
                .contains("COALESCE(heartbeat_at, started_at, updated_at) < ?");
        assertThat(sql(AdminFetchAttemptDao.class, "listStalePending", params))
                .contains("status = 'PENDING'")
                .contains("dispatched_at IS NOT NULL")
                .contains("dispatched_at < ?");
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
        Map<String, Object> rejection = new HashMap<>();
        rejection.put("taskUuid", "task-1");
        rejection.put("attemptUuid", "attempt-1");
        rejection.put("reportType", "result");
        rejection.put("reason", "lease_expired");
        assertThat(sql(AdminFetchTaskEventDao.class, "countRejectionEvent", rejection))
                .contains("COUNT(*)")
                .contains("event_type = 'ATTEMPT_RESULT'")
                .contains("payload->>'attemptUuid' = ?")
                .contains("payload->>'reportType' = ?")
                .contains("payload->>'reason' = ?");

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
        // 阻塞项 4：残留 PROCESSING 占位记录的运维清理语句
        Map<String, Object> cleanup = new HashMap<>();
        cleanup.put("cutoff", OffsetDateTime.now());
        assertThat(sql(AdminIdempotencyDao.class, "deleteStaleProcessing", cleanup))
                .contains("DELETE FROM alphafrog_admin_idempotency")
                .contains("status = 'PROCESSING'")
                .contains("updated_at < ?");
        // 阻塞项 4/6：两个命名空间的事务级咨询锁
        Map<String, Object> lock = new HashMap<>();
        lock.put("namespace", 1);
        lock.put("key", 2);
        assertThat(sql(FetchAdvisoryLockDao.class, "acquireXactLock", lock))
                .contains("SELECT 1 FROM (SELECT pg_advisory_xact_lock(?, ?)) AS locked");
    }

    /**
     * 第二轮复核问题 1：pg_advisory_xact_lock 虽然在 PostgreSQL 里返回 void，
     * 但这条 SELECT 仍然返回一行结果；DAO 如果声明成 void，MyBatis 在真实数据库上会报
     * "No constructor found in void matching [java.lang.Object]"。
     *
     * <p>这里检查两件事：方法返回类型和 MappedStatement 的结果映射类型不是 void、
     * 是可映射的整数类型；绑定后的 SQL 用「SELECT 1 FROM (SELECT ...) AS locked」包裹写法。</p>
     */
    @Test
    void advisoryLockDaoDeclaresMappableIntegerResultAndUsesWrapperSql() throws Exception {
        Method method = FetchAdvisoryLockDao.class.getMethod("acquireXactLock", int.class, int.class);
        assertThat(method.getReturnType())
                .as("acquireXactLock 不能声明成 void，必须是 Integer 或 int 这种 MyBatis 可映射类型")
                .isNotEqualTo(void.class);
        assertThat(boxedType(method.getReturnType()))
                .as("acquireXactLock 的返回类型应是 Integer/int")
                .isEqualTo(Integer.class);

        MappedStatement statement =
                configuration.getMappedStatement(FetchAdvisoryLockDao.class.getName() + ".acquireXactLock");
        assertThat(statement.getResultMaps())
                .as("MappedStatement 必须有结果映射，不能是 void")
                .isNotEmpty();
        for (ResultMap resultMap : statement.getResultMaps()) {
            assertThat(resultMap.getType())
                    .as("结果映射类型不能是 void")
                    .isNotEqualTo(void.class);
            assertThat(boxedType(resultMap.getType()))
                    .as("结果映射类型应是 MyBatis 可映射的 Integer/int")
                    .isEqualTo(Integer.class);
        }

        Map<String, Object> params = new HashMap<>();
        params.put("namespace", 1);
        params.put("key", 2);
        String boundSql = sql(FetchAdvisoryLockDao.class, "acquireXactLock", params);
        assertThat(boundSql)
                .as("SQL 必须用 SELECT 1 包一层，避免把 pg_advisory_xact_lock 的 void 结果交给 MyBatis 映射")
                .startsWith("SELECT 1 FROM (SELECT pg_advisory_xact_lock(?, ?)) AS locked")
                .doesNotStartWith("SELECT pg_advisory_xact_lock");
    }

    /**
     * 用真实 MyBatis SqlSession + 最小假 JDBC 执行 acquireXactLock：
     * 假 PreparedStatement 收到 SQL 和两个绑定参数后返回一行 1；
     * 如果 DAO 还是旧的 void 声明，MyBatis 会在构造结果对象时抛 ExecutorException，本用例会失败；
     * 返回 Integer 的包裹 SQL 则应正常返回 1。
     */
    @Test
    void advisoryLockDaoExecutesThroughRealMyBatisAndReturnsOne() throws Exception {
        List<Integer> boundInts = new ArrayList<>();
        AtomicReference<String> executedSql = new AtomicReference<>();
        FakeJdbc fakeJdbc = new FakeJdbc(boundInts, executedSql);
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenAnswer(inv -> fakeJdbc.connection());

        Configuration execConfig = new Configuration();
        execConfig.setEnvironment(new Environment("advisory-lock-fake-jdbc",
                new JdbcTransactionFactory(), dataSource));
        execConfig.addMapper(FetchAdvisoryLockDao.class);

        Object result;
        try (SqlSession session = new DefaultSqlSessionFactory(execConfig).openSession()) {
            // 通过反射调用，让本用例在旧代码把方法声明成 void 时仍然能编译到运行时，
            // 然后在真实 MyBatis 执行阶段报错失败（而不是在编译阶段就看不到运行结果）
            Method method = FetchAdvisoryLockDao.class.getMethod("acquireXactLock", int.class, int.class);
            try {
                result = method.invoke(session.getMapper(FetchAdvisoryLockDao.class), 11, 22);
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw e;
            }
        }

        assertThat(result).as("包裹 SQL 的固定返回值 1 应被 MyBatis 映射成 Integer 1").isEqualTo(1);
        assertThat(boundInts).as("namespace 和 key 两个参数应按顺序绑定").containsExactly(11, 22);
        assertThat(executedSql.get())
                .isEqualTo("SELECT 1 FROM (SELECT pg_advisory_xact_lock(?, ?)) AS locked");
    }

    /** 最小假 JDBC：只为驱动真实 MyBatis 执行一条返回一行整数 1 的查询，不连任何数据库。 */
    private static final class FakeJdbc {
        private final ResultSetMetaData metaData;
        private final ResultSet resultSet;
        private final PreparedStatement preparedStatement;
        private final Connection connection;

        FakeJdbc(List<Integer> boundInts, AtomicReference<String> executedSql) {
            this.metaData = (ResultSetMetaData) Proxy.newProxyInstance(
                    ResultSetMetaData.class.getClassLoader(),
                    new Class<?>[]{ResultSetMetaData.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getColumnCount" -> 1;
                        case "getColumnLabel", "getColumnName" -> "locked";
                        case "getColumnType" -> Types.INTEGER;
                        case "getColumnClassName" -> Integer.class.getName();
                        case "getColumnTypeName" -> "int4";
                        case "toString" -> "FakeResultSetMetaData";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            AtomicInteger rowIndex = new AtomicInteger();
            this.resultSet = (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "next" -> rowIndex.getAndIncrement() == 0;
                        case "getMetaData" -> metaData;
                        case "getInt" -> 1;
                        case "getObject" -> 1;
                        case "getString" -> "1";
                        case "wasNull" -> false;
                        case "isClosed" -> false;
                        case "close" -> null;
                        case "toString" -> "FakeResultSet";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            Object[] connectionHolder = new Object[1];
            this.preparedStatement = (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "setInt" -> {
                            boundInts.add((Integer) args[1]);
                            yield null;
                        }
                        case "execute" -> true;
                        case "executeQuery" -> resultSet;
                        case "getResultSet" -> resultSet;
                        case "getMoreResults" -> false;
                        case "getUpdateCount" -> -1;
                        case "isClosed" -> false;
                        case "getConnection" -> connectionHolder[0];
                        case "getWarnings" -> null;
                        case "close", "clearParameters" -> null;
                        case "toString" -> "FakePreparedStatement";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            this.connection = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "prepareStatement" -> {
                            executedSql.set((String) args[0]);
                            yield preparedStatement;
                        }
                        case "getAutoCommit" -> false;
                        case "setAutoCommit" -> null;
                        case "commit", "rollback", "close" -> null;
                        case "isClosed" -> false;
                        case "getWarnings" -> null;
                        case "toString" -> "FakeConnection";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            connectionHolder[0] = connection;
        }

        Connection connection() {
            return connection;
        }

        private static Object defaultValue(Class<?> type) {
            if (!type.isPrimitive()) {
                return null;
            }
            if (type == boolean.class) {
                return false;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == double.class) {
                return 0d;
            }
            if (type == float.class) {
                return 0f;
            }
            if (type == short.class) {
                return (short) 0;
            }
            if (type == byte.class) {
                return (byte) 0;
            }
            if (type == char.class) {
                return '\0';
            }
            return null;
        }
    }

    private static Class<?> boxedType(Class<?> type) {
        if (type == int.class) {
            return Integer.class;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        return type;
    }

    // ==================== 辅助方法 ====================

    private static List<Class<?>> mapperClasses() {
        return List.of(
                AdminFetchJobDao.class,
                AdminFetchTaskDao.class,
                AdminFetchAttemptDao.class,
                AdminFetchTaskEventDao.class,
                AdminIdempotencyDao.class,
                FetchAdvisoryLockDao.class);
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
