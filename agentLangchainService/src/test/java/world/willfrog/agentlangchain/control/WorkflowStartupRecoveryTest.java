package world.willfrog.agentlangchain.control;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agentlangchain.control.scheduler.LangchainSchedulerMetrics;
import world.willfrog.agentlangchain.control.dualpool.SchedulerVersionPolicy;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipeline;
import world.willfrog.agentlangchain.gateway.GatewayTestFixtures;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowStartupRecoveryTest {

    private static final String GENERATION = "gen-" + "a".repeat(64);

    private AgentRunMapper runMapper;
    private LangchainLinearRunPipeline pipeline;
    private AgentRunEventService eventService;
    private AgentRunFinalizationService finalizationService;
    private LangchainSchedulerMetrics schedulerMetrics;
    private SchedulerVersionPolicy schedulerVersionPolicy;
    private WorkflowStartupRecovery recovery;

    @BeforeEach
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        pipeline = mock(LangchainLinearRunPipeline.class);
        eventService = mock(AgentRunEventService.class);
        finalizationService = mock(AgentRunFinalizationService.class);
        schedulerMetrics = mock(LangchainSchedulerMetrics.class);
        schedulerVersionPolicy = mock(SchedulerVersionPolicy.class);
        // 归属判定由 gateway 承担；这里用真实判定 + 测试固定身份，扫描/认领语句参数保持原样。
        recovery = new WorkflowStartupRecovery(
                runMapper, pipeline, eventService, finalizationService,
                GatewayTestFixtures.withIdentity(runMapper, "stable", GENERATION),
                schedulerVersionPolicy);
        ReflectionTestUtils.setField(recovery, "schedulerMetrics", schedulerMetrics);
        ReflectionTestUtils.setField(recovery, "maxRestartAttempts", 1);
        ReflectionTestUtils.setField(recovery, "scanLimit", 100);
    }

    @Test
    void frozenPlanIsClaimedOnceAndQueuedWithoutReplanning() {
        AgentRun candidate = run(AgentRunStatus.EXECUTING, 0, "{\"items\":[]}");
        AgentRun claimed = run(AgentRunStatus.RECEIVED, 1, candidate.getPlanJson());
        when(runMapper.claimStartupRestartForDeployment(
                "run-1", "stable", null, AgentRunStatus.EXECUTING, 0, 1)).thenReturn(1);
        when(runMapper.findById("run-1")).thenReturn(claimed);
        when(pipeline.launchRestartedAsync(claimed)).thenReturn(true);

        recovery.recoverOne(candidate);

        verify(pipeline).launchRestartedAsync(claimed);
        verify(pipeline, never()).launchAsync(claimed);
        verify(eventService).append(eq("run-1"), eq("user-1"),
                eq("WORKFLOW_RESTART_QUEUED"), anyMap());
    }

    @Test
    void restartAttemptLimitFailsClearlyWithoutScheduling() {
        AgentRun candidate = run(AgentRunStatus.EXECUTING, 1, "{\"items\":[]}");
        when(runMapper.failStartupRecovery(
                "run-1", "user-1",
                AgentRunStatus.EXECUTING, "workflow_restart_attempts_exhausted")).thenReturn(1);

        recovery.recoverOne(candidate);

        verify(pipeline, never()).launchRestartedAsync(candidate);
        verify(eventService).append(eq("run-1"), eq("user-1"),
                eq("WORKFLOW_RESTART_REJECTED"), anyMap());
        verify(finalizationService).publishFinalizedEvent("run-1", "user-1", "FAILED");
        verify(schedulerMetrics).recordCompletion(AgentRunStatus.FAILED);
    }

    @Test
    void cancelingRunIsFinishedAsCanceledAndNeverQueued() {
        AgentRun candidate = run(AgentRunStatus.CANCELING, 0, "{}");
        when(runMapper.completeStartupCancellation("run-1", "user-1")).thenReturn(1);

        recovery.recoverOne(candidate);

        verify(pipeline, never()).launchRestartedAsync(candidate);
        verify(finalizationService).publishFinalizedEvent("run-1", "user-1", "CANCELED");
        verify(schedulerMetrics).recordCompletion(AgentRunStatus.CANCELED);
    }

    @Test
    void dualPoolRunIsNotClaimedAfterProcessRestart() {
        AgentRun candidate = run(AgentRunStatus.EXECUTING, 0, "{\"items\":[]}");
        when(schedulerVersionPolicy.isDualPoolFamily(candidate)).thenReturn(true);

        recovery.recoverOne(candidate);

        verify(runMapper, never()).claimStartupRestartForDeployment(
                anyString(), anyString(), nullable(String.class), any(), anyInt(), anyInt());
        verify(pipeline, never()).launchAsync(any());
        verify(pipeline, never()).launchRestartedAsync(any());
    }

    private AgentRun run(AgentRunStatus status, int restartAttempt, String planJson) {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("user-1");
        run.setDeploymentId("stable");
        run.setDeploymentGenerationId(GENERATION);
        run.setStatus(status);
        run.setRestartAttempt(restartAttempt);
        run.setPlanJson(planJson);
        return run;
    }
}
