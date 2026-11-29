package world.willfrog.agent.tools.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.service.SearchEvidenceJudgeService;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class SearchToolsEvaluateIdentityTest {
    @AfterEach
    void clearContext() {
        AgentContext.clear();
    }

    @Test
    void prepareArgumentsEvaluatesThroughAgentExperimentClient() {
        AgentContext.setRunId("root-1");
        AgentExperimentClient experiments = mock(AgentExperimentClient.class,
                withSettings().mockMaker("mock-maker-inline"));
        when(experiments.evaluate(eq("root-1"), eq("exp-1"), anyString(), anyString()))
                .thenReturn(EvaluationValue.newBuilder().setValueJson("7").setAssignmentId("assign-1")
                        .setSource(ValueSource.newBuilder().setKind(ValueSourceKind.EXPERIMENT)
                                .setConfigurationScopeInstanceId("platform-1")
                                .setConfigurationVersion(1).setCandidateId("cand-1"))
                        .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                                .setScopeInstanceId("platform-1").setRouteTag("main-beta"))
                        .build());
        @SuppressWarnings("unchecked")
        ObjectProvider<AgentExperimentClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(experiments);
        SearchTools tools = new SearchTools(new ObjectMapper(), mock(SearchEvidenceJudgeService.class), provider);
        ReflectionTestUtils.setField(tools, "maxResultsExperimentId", "exp-1");

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        assertEquals(7, prepared.request().getMaxResults());
        verify(experiments).evaluate(eq("root-1"), eq("exp-1"), anyString(), anyString());
    }

    @Test
    void unenrolledOrdinaryDefaultDoesNotRecordUsage() {
        AgentContext.setRunId("root-1");
        AgentContext.setToolCallId("tool-1");
        AgentExperimentClient experiments = mock(AgentExperimentClient.class,
                withSettings().mockMaker("mock-maker-inline"));
        when(experiments.evaluate(eq("root-1"), eq("exp-1"), anyString(), anyString()))
                .thenReturn(EvaluationValue.newBuilder().setValueJson("7")
                        .setSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)
                                .setConfigurationScopeInstanceId("platform-1")
                                .setBusinessDefaultSourceJson("{\"revision\":1}"))
                        .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                                .setScopeInstanceId("platform-1").setRouteTag("main-beta"))
                        .build());
        @SuppressWarnings("unchecked")
        ObjectProvider<AgentExperimentClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(experiments);
        SearchTools tools = new SearchTools(new ObjectMapper(), mock(SearchEvidenceJudgeService.class), provider);
        ReflectionTestUtils.setField(tools, "maxResultsExperimentId", "exp-1");

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        assertEquals(7, prepared.request().getMaxResults());
        assertEquals("ORDINARY_DEFAULT", prepared.experimentDetails().get("source_kind"));
        Object usage = ReflectionTestUtils.invokeMethod(tools, "freezeUsage", prepared);
        assertNull(usage);
        ReflectionTestUtils.invokeMethod(tools, "reportUsage", usage,
                "{\"ok\":true,\"error_code\":\"\",\"hit_count\":0}");
        verify(experiments, never()).recordUsage(any(), any(), any());
    }
}
