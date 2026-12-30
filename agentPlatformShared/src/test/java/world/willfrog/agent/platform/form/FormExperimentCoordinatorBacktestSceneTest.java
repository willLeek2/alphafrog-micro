package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * 规则分仓回测场景在抽样前冻结为旧形态；不改 {@link FormExperimentCoordinatorTest}。
 */
class FormExperimentCoordinatorBacktestSceneTest {

    private static final String RUN_ID = "run-backtest-1";
    private static final String USER_ID = "user-1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private AgentRunMapper runMapper;
    private AgentExperimentClient experimentClient;
    private AgentLlmLocalConfigLoader configLoader;
    private FormExperimentCoordinator coordinator;

    @BeforeEach
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        experimentClient = mock(AgentExperimentClient.class, withSettings().mockMaker("mock-maker-inline"));
        configLoader = mock(AgentLlmLocalConfigLoader.class);
        when(configLoader.current()).thenReturn(Optional.empty());
        coordinator = new FormExperimentCoordinator(runMapper, experimentClient, configLoader, JSON);
        coordinator.setRetryBackoffMillis(0L);
        coordinator.setArchitectureExperimentIdFallback("exp-should-not-sample");
    }

    @Test
    void freezeFormSkipsExperimentSamplingForPortfolioRuleBacktest() throws Exception {
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.setArchitectureExperimentId("exp-live");
        when(configLoader.current()).thenReturn(Optional.of(properties));
        stubRun("{\"scenario\":\"portfolio_rule_backtest\",\"readOnlyBacktest\":true}");

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_SCENARIO_FIXED_LEGACY);
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_HOT_DEFAULT);
        verifyNoInteractions(experimentClient);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormDoesNotTreatOtherScenarioAsBacktestShortCircuit() {
        stubRun("{\"scenario\":\"general_research\"}");
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.setArchitectureExperimentId("");
        when(configLoader.current()).thenReturn(Optional.of(properties));

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        assertThat(outcome.formExperiment().skippedReason)
                .isEqualTo(FormExperimentCoordinator.SKIPPED_NO_EXPERIMENT);
        assertThat(outcome.formExperiment().skippedReason)
                .isNotEqualTo(FormExperimentCoordinator.SKIPPED_SCENARIO_FIXED_LEGACY);
    }

    private void stubRun(String contextJson) {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("context_json", contextJson);
        try {
            run.setExt(JSON.writeValueAsString(ext));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);
    }
}
