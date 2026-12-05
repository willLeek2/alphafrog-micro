package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 工作流启动恢复 SQL 的 host-only MyBatis 绑定与原子条件合同。 */
class AgentRunMapperWorkflowRestartBindingTest {

    private static final List<String> STATEMENTS = List.of(
            "updateStatus",
            "updateStatusWithTtl",
            "updatePlanJson",
            "updateExecutionCheckpoint",
            "updateTerminalSnapshot",
            "updateSnapshotIfStatus",
            "persistCancelDisposition",
            "pauseSnapshotWithTtl",
            "cancelTerminalSnapshotWithTtl",
            "updateResumedTerminal",
            "resetForResume",
            "completeStartupCancellation",
            "failStartupRecovery",
            "findByIdForDeployment",
            "findByIdAndUserForDeployment",
            "listStartupRecoveryCandidatesForDeployment",
            "claimStartupRestartForDeployment",
            "listNonTerminalDeploymentGenerations",
            "failNonTerminalRunsForDeploymentGeneration",
            "countNonTerminalRunsForDeploymentGeneration",
            "failOrphanedNonTerminalRunsForDeploymentGeneration",
            "admitFollowUpForDeployment",
            "claimResumeLauncher",
            "takeoverExpiredResumeLauncher",
            "listActiveToolJobAnchorsForDeployment",
            "listResumeReadyAnchorsForDeployment",
            "listStuckAtCasStatusAnchorsForDeployment");

    private Configuration configuration;
    private Map<String, Set<String>> methodParams;

    @BeforeEach
    void setUp() throws Exception {
        configuration = new Configuration();
        configuration.addMapper(AgentRunMapper.class);
        String resource = "mapper/AgentRunMapper.xml";
        try (InputStream in = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(in, configuration, resource,
                    configuration.getSqlFragments()).parse();
        }
        methodParams = new HashMap<>();
        for (Method method : AgentRunMapper.class.getDeclaredMethods()) {
            Set<String> names = java.util.Arrays.stream(method.getParameters())
                    .map(Parameter::getAnnotations)
                    .flatMap(java.util.Arrays::stream)
                    .filter(org.apache.ibatis.annotations.Param.class::isInstance)
                    .map(org.apache.ibatis.annotations.Param.class::cast)
                    .map(org.apache.ibatis.annotations.Param::value)
                    .collect(Collectors.toSet());
            methodParams.put(method.getName(), names);
        }
    }

    @Test
    void everyWorkflowRestartMethodHasMatchingXmlParameters() {
        for (String id : STATEMENTS) {
            MappedStatement statement = statement(id);
            Map<String, Object> parameters = dummyParameters(methodParams.get(id));
            BoundSql sql = statement.getSqlSource().getBoundSql(parameters);
            Set<String> xmlParams = sql.getParameterMappings().stream()
                    .map(ParameterMapping::getProperty)
                    .map(name -> name.contains(".") ? name.substring(0, name.indexOf('.')) : name)
                    .collect(Collectors.toSet());
            assertThat(xmlParams).as(id + " XML 参数必须与 Java @Param 一致")
                    .isSubsetOf(methodParams.get(id));
        }
    }

    @Test
    void startupDiscoveryIsBoundedAndExcludesManualWaiting() {
        MappedStatement statement = statement("listStartupRecoveryCandidatesForDeployment");
        assertThat(statement.getSqlCommandType()).isEqualTo(SqlCommandType.SELECT);
        String sql = normalizedSql(statement.getBoundSql(Map.of(
                "startedBefore", OffsetDateTime.now(),
                "deploymentId", "stable",
                "laneTag", "lane-a",
                "limit", 100)));
        assertThat(sql)
                .contains("started_at < ?")
                .contains("LIMIT ?")
                .contains("deployment_id = ?")
                .contains("lane_tag = ?")
                .contains("'WAITING_TOOL_JOB'")
                .contains("'CANCELING'")
                .contains("COALESCE(tool_job_anchor_json, '{}'::jsonb) <> '{}'::jsonb")
                .doesNotContain("'WAITING'");
    }

    @Test
    void runInsertAndRecoveryReadsPersistTheImmutableLaneTag() {
        String insert = normalizedSql(statement("insert").getBoundSql(dummyParameters(methodParams.get("insert"))));
        String recovery = normalizedSql(statement("listStartupRecoveryCandidatesForDeployment").getBoundSql(Map.of(
                "startedBefore", OffsetDateTime.now(),
                "deploymentId", "stable",
                "laneTag", "lane-a",
                "limit", 100)));
        assertThat(insert).contains("lane_tag");
        assertThat(recovery).contains("lane_tag");
    }

    @Test
    void everyAgentRunReadRestoresThePersistedLaneTag() {
        for (String id : List.of(
                "findById",
                "findByIdForDeployment",
                "findByIdAndUser",
                "findByIdAndUserForDeployment",
                "listByUser",
                "listByStatusAndUpdatedAfter",
                "listByStatusAndUpdatedAfterComposite",
                "listStartupRecoveryCandidatesForDeployment",
                "listActiveToolJobAnchorsForDeployment",
                "listResumeReadyAnchorsForDeployment",
                "listStuckAtCasStatusAnchorsForDeployment")) {
            Map<String, Object> parameters = dummyParameters(methodParams.get(id));
            if (parameters.containsKey("statuses")) {
                parameters.put("statuses", List.of(AgentRunStatus.COMPLETED));
            }
            String sql = normalizedSql(statement(id).getBoundSql(parameters));
            assertThat(sql).as(id + " 必须恢复受理时的泳道标签")
                    .contains("lane_tag");
        }
    }

    @Test
    void restartClaimIsNarrowCasAndCannotClearAnActiveToolAnchor() {
        String sql = normalizedSql(statement("claimStartupRestartForDeployment").getBoundSql(Map.of(
                "id", "run-1",
                "deploymentId", "stable",
                "laneTag", "lane-a",
                "expectedStatus", AgentRunStatus.EXECUTING,
                "expectedRestartAttempt", 0,
                "maxRestartAttempts", 1)));
        assertThat(sql)
                .contains("status = 'RECEIVED'")
                .contains("restart_attempt = restart_attempt + 1")
                .contains("tool_job_anchor_json = '{}'::jsonb")
                .contains("status = ?")
                .contains("restart_attempt = ?")
                .contains("restart_attempt < ?")
                .contains("deployment_id = ?")
                .contains("lane_tag = ?")
                .doesNotContain("deployment_generation_id = ?")
                .contains("COALESCE(tool_job_anchor_json, '{}'::jsonb) = '{}'::jsonb")
                .doesNotContain("execution_checkpoint_json = '{}'::jsonb");
    }

    @Test
    void cancellationAndFailureHaveExpectedStatusFencesWithoutDeploymentIdentity() {
        String cancel = normalizedSql(statement("completeStartupCancellation")
                .getBoundSql(Map.of(
                        "id", "run-1",
                        "userId", "user-1")));
        String fail = normalizedSql(statement("failStartupRecovery").getBoundSql(Map.of(
                "id", "run-1",
                "userId", "user-1",
                "expectedStatus", AgentRunStatus.EXECUTING,
                "lastError", "invalid")));
        assertThat(cancel).contains("status = 'CANCELED'", "status = 'CANCELING'")
                .doesNotContain("deployment_id", "deployment_generation_id");
        assertThat(fail).contains("status = 'FAILED'", "status = ?", "last_error = ?")
                .doesNotContain("deployment_id", "deployment_generation_id");
    }

    @Test
    void shutdownAndOrphanCleanupUseGenerationFencesAndTheOrphanWriteIsBounded() {
        Map<String, Object> parameters = Map.of(
                "deploymentId", "beta-a",
                "deploymentGenerationId", "gen-" + "a".repeat(64),
                "lastError", "deadline_exceeded",
                "limit", 32);
        String shutdown = normalizedSql(statement("failNonTerminalRunsForDeploymentGeneration")
                .getBoundSql(parameters));
        String orphan = normalizedSql(statement("failOrphanedNonTerminalRunsForDeploymentGeneration")
                .getBoundSql(parameters));
        String candidates = normalizedSql(statement("listNonTerminalDeploymentGenerations")
                .getBoundSql(Map.of(
                        "excludedDeploymentId", "beta-a",
                        "excludedDeploymentGenerationId", "gen-" + "b".repeat(64))));

        assertThat(shutdown)
                .contains("deployment_id = ?", "deployment_generation_id = ?", "status = 'FAILED'")
                .contains("status NOT IN ('COMPLETED', 'PARTIAL', 'FAILED', 'CANCELED', 'EXPIRED')")
                .contains("scheduler_version IS DISTINCT FROM 'DUAL_POOL_V2'");
        assertThat(orphan)
                .contains("WITH candidates AS", "LIMIT ?", "FOR UPDATE SKIP LOCKED")
                .contains("deployment_id <> 'stable'", "deployment_id = ?",
                        "deployment_generation_id = ?", "status = 'FAILED'")
                .contains("scheduler_version IS DISTINCT FROM 'DUAL_POOL_V2'",
                        "run.scheduler_version IS DISTINCT FROM 'DUAL_POOL_V2'");
        assertThat(candidates)
                .contains("SELECT DISTINCT deployment_id")
                .contains("deployment_id <> 'stable'")
                .contains("scheduler_version IS DISTINCT FROM 'DUAL_POOL_V2'")
                .contains("NOT (deployment_id = ? AND deployment_generation_id = ?)")
                .doesNotContain("LIMIT ?", "(deployment_id, deployment_generation_id) > (?, ?)");
    }

    @Test
    void admissionClaimAndDiscoveryQueriesAlwaysCompareDeploymentAndLane() {
        for (String id : List.of(
                "findByIdForDeployment",
                "findByIdAndUserForDeployment",
                "listStartupRecoveryCandidatesForDeployment",
                "claimStartupRestartForDeployment",
                "admitFollowUpForDeployment",
                "claimResumeLauncher",
                "takeoverExpiredResumeLauncher",
                "listActiveToolJobAnchorsForDeployment",
                "listResumeReadyAnchorsForDeployment",
                "listStuckAtCasStatusAnchorsForDeployment")) {
            Map<String, Object> parameters = dummyParameters(methodParams.get(id));
            String sql = normalizedSql(statement(id).getBoundSql(parameters));
            assertThat(sql).as(id)
                    .contains("deployment_id = ?")
                    .contains("lane_tag = ?")
                    .doesNotContain("deployment_generation_id = ?");
        }
    }

    @Test
    void userFollowUpAndResumeCannotReopenRunAfterDeletionStarts() {
        for (String id : List.of("admitFollowUpForDeployment", "resetForResume")) {
            String sql = normalizedSql(statement(id).getBoundSql(dummyParameters(methodParams.get(id))));
            assertThat(sql).as(id).contains("deletion_started_at IS NULL");
        }
    }

    @Test
    void ordinaryPipelineWritesCompareExactSourceStatusWithoutDeploymentIdentity() {
        for (String id : List.of(
                "updateStatus",
                "updateStatusWithTtl",
                "updatePlanJson",
                "updateExecutionCheckpoint",
                "updateTerminalSnapshot")) {
            String sql = normalizedSql(statement(id)
                    .getBoundSql(dummyParameters(methodParams.get(id))));
            assertThat(sql).as(id)
                    .contains("status = ?")
                    .doesNotContain("deployment_id")
                    .doesNotContain("deployment_generation_id = ?")
                    .doesNotContain("status NOT IN ('COMPLETED', 'PARTIAL', 'FAILED', 'CANCELED', 'EXPIRED')");
        }

        String resumed = normalizedSql(statement("updateResumedTerminal")
                .getBoundSql(dummyParameters(methodParams.get("updateResumedTerminal"))));
        assertThat(resumed)
                .doesNotContain("deployment_id", "deployment_generation_id")
                .contains("status = 'EXECUTING'")
                .contains("resumeToken")
                .contains("resumeLeaseVersion")
                .contains("resumeLauncherOwnerId");
    }

    @Test
    void cancelAndPauseControlWritesStayAtomicWithBusinessFieldConditions() {
        String snapshot = normalizedSql(statement("updateSnapshotIfStatus")
                .getBoundSql(dummyParameters(methodParams.get("updateSnapshotIfStatus"))));
        String anchoredCancel = normalizedSql(statement("persistCancelDisposition")
                .getBoundSql(dummyParameters(methodParams.get("persistCancelDisposition"))));
        String pause = normalizedSql(statement("pauseSnapshotWithTtl")
                .getBoundSql(dummyParameters(methodParams.get("pauseSnapshotWithTtl"))));
        String cancel = normalizedSql(statement("cancelTerminalSnapshotWithTtl")
                .getBoundSql(dummyParameters(methodParams.get("cancelTerminalSnapshotWithTtl"))));
        String clearActive = normalizedSql(statement("clearActiveToolJobAnchor")
                .getBoundSql(dummyParameters(methodParams.get("clearActiveToolJobAnchor"))));

        assertThat(snapshot)
                .contains("snapshot_json = CASE")
                .contains("CAST(? AS jsonb)")
                .contains("status = ?")
                .doesNotContain("SET status = 'CANCELED'")
                .doesNotContain("deployment_id", "deployment_generation_id");
        assertThat(anchoredCancel)
                .contains("'runDisposition', 'CANCELED'")
                .contains("WHEN scheduler_version = 'DUAL_POOL_V2'")
                .contains("tool_job_anchor_json ->> 'runDisposition' IS DISTINCT FROM 'CANCELED'")
                .contains("THEN run_control_version + 1")
                .contains("tool_job_anchor_json ->> 'operationId' = ?")
                .contains("status = ?");
        assertThat(clearActive)
                .contains("tool_job_anchor_json ->> 'operationId' = ?")
                .contains("tool_job_anchor_json ->> 'runDisposition' IS DISTINCT FROM 'CANCELED'");
        assertThat(pause)
                .contains("status = 'WAITING'")
                .contains("snapshot_json = CASE")
                .contains("CAST(? AS jsonb)")
                .contains("ttl_expires_at = ?")
                .contains("status = ?")
                .contains("status NOT IN ('COMPLETED', 'PARTIAL', 'FAILED', 'CANCELED', 'EXPIRED')")
                .doesNotContain("deployment_id", "deployment_generation_id");
        assertThat(cancel)
                .contains("status = 'CANCELED'")
                .contains("snapshot_json = CASE")
                .contains("CAST(? AS jsonb)")
                .contains("WHEN scheduler_version IN ('DUAL_POOL_V1', 'DUAL_POOL_V2') THEN run_control_version + 1")
                .contains("ttl_expires_at = ?")
                .contains("status NOT IN ('COMPLETED', 'PARTIAL', 'FAILED', 'CANCELED', 'EXPIRED')")
                .contains("tool_job_anchor_json IS NULL OR tool_job_anchor_json = '{}'::jsonb")
                .doesNotContain("deployment_id", "deployment_generation_id");
    }

    @Test
    void onlyResumeLauncherClaimsKeepTheDeploymentFence() {
        // 认领入口（README/清单里的 claim 点）保留部署与泳道栅栏：只允许本部署、本泳道赢下。
        for (String id : List.of("claimResumeLauncher", "takeoverExpiredResumeLauncher")) {
            Map<String, Object> parameters = new HashMap<>();
            parameters.put("deploymentIdentity",
                    new DeploymentIdentity("beta-a", "gen-" + "a".repeat(64)));
            parameters.put("laneTag", "lane-a");
            String sql = normalizedSql(statement(id).getBoundSql(parameters));
            assertThat(sql).as(id)
                    .contains("deployment_id = ?")
                    .contains("lane_tag = ?")
                    .doesNotContain("deployment_generation_id = ?");
        }

        // 认领之后的业务 CAS 只用业务字段（operationId、token、leaseVersion、owner、status）。
        for (String id : List.of(
                "updateToolJobAnchor",
                "updateToolJobAnchorAndStatus",
                "persistCancelDisposition",
                "persistPauseDisposition",
                "clearPausedToolJobAnchor",
                "updateActiveToolJobAnchor",
                "updateLiveDagBlockingToolJobAnchor",
                "cancelToolJobAnchorFromStatuses",
                "clearActiveToolJobAnchor",
                "promoteExpiredDagBlockingWorkerLost",
                "updateDagCleanupToolJobAnchor",
                "markToolJobCheckpointFailed",
                "markToolJobCheckpointFailurePending",
                "clearToolJobCheckpointFailurePending",
                "casUpdateStatus",
                "promoteCasStatusToResumeReady",
                "casUpdateAnchorResumeState",
                "heartbeatResumeLauncher",
                "acceptResumeHandoff",
                "clearAcceptedResumeHandoff",
                "updateToolJobCheckpoint",
                "clearToolJobAnchorWithToken")) {
            String sql = normalizedSql(statement(id).getBoundSql(Map.of()));
            assertThat(sql).as(id)
                    .doesNotContain("deployment_id")
                    .doesNotContain("deployment_generation_id = ?");
        }
    }

    @Test
    void cancelTerminalCasAcceptsEveryCancelWindowStatusWithOperationFence() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("id", "run-cancel");
        parameters.put("toolJobAnchorJson", "{}");
        parameters.put("newStatus", AgentRunStatus.CANCELED);
        parameters.put("expectedOperationId", "run-cancel:call-1:1");

        String sql = normalizedSql(statement("cancelToolJobAnchorFromStatuses")
                .getBoundSql(parameters));
        assertThat(sql)
                .contains("status IN ('WAITING_TOOL_JOB', 'EXECUTING', 'WAITING', 'RECEIVED')")
                .contains("tool_job_anchor_json ->> 'operationId' = ?");
    }

    @Test
    void canceledToolJobCannotBeChangedBackToCheckpointFailureOrStaleDisposition() {
        for (String id : List.of("markToolJobCheckpointFailed", "markToolJobCheckpointFailurePending")) {
            String sql = normalizedSql(statement(id).getBoundSql(Map.of()));
            assertThat(sql).as(id)
                    .contains("tool_job_anchor_json ->> 'runDisposition' IS DISTINCT FROM 'CANCELED'");
        }
        for (String id : List.of("updateToolJobAnchor", "updateToolJobAnchorAndStatus",
                "updateActiveToolJobAnchor", "updateToolJobAnchorAndStatusByOperation")) {
            String sql = normalizedSql(statement(id).getBoundSql(Map.of()));
            assertThat(sql).as(id)
                    .contains("tool_job_anchor_json ->> 'runDisposition' IS DISTINCT FROM 'CANCELED'")
                    .contains("CAST(? AS jsonb) ->> 'runDisposition' = 'CANCELED'");
        }
    }

    @Test
    void legacyToolJobTestOverloadDoesNotAddAnUnknownDeploymentParameter() {
        String sql = normalizedSql(statement("updateToolJobAnchor").getBoundSql(Map.of()));
        assertThat(sql)
                .doesNotContain("deployment_id = ?")
                .doesNotContain("deployment_generation_id = ?");
    }

    private MappedStatement statement(String id) {
        String fullId = AgentRunMapper.class.getName() + "." + id;
        assertThat(configuration.hasStatement(fullId)).as(id + " 必须存在").isTrue();
        return configuration.getMappedStatement(fullId);
    }

    private Map<String, Object> dummyParameters(Set<String> names) {
        Map<String, Object> values = new HashMap<>();
        for (String name : names) {
            values.put(name, switch (name) {
                case "startedBefore" -> OffsetDateTime.now();
                case "ttlExpiresAt" -> OffsetDateTime.now();
                case "deploymentId" -> "stable";
                case "laneTag" -> "lane-a";
                case "status" -> AgentRunStatus.EXECUTING;
                case "expectedStatus" -> AgentRunStatus.EXECUTING;
                case "limit", "expectedRestartAttempt", "maxRestartAttempts" -> 1;
                default -> "value";
            });
        }
        return values;
    }

    private String normalizedSql(BoundSql boundSql) {
        return boundSql.getSql().replaceAll("\\s+", " ").trim();
    }
}
