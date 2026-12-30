package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.entity.AgentRun;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentRunEventServiceBacktestFollowUpTest extends AgentRunEventServiceTestSupport {

    @Test
    void refreshCapabilitySnapshotRecomposesBacktestWhitelistEvenInSkillMode() throws Exception {
        AgentRun existing = run("r1", "u1");
        existing.setExt(objectMapper.writeValueAsString(Map.of(
                "turn_generation", 1,
                "form_experiment", Map.of("applied", Map.of("mode", "SKILL_ON_DEMAND")),
                "context_json", Map.of("scenario", "portfolio_rule_backtest"))));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(existing);
        when(runMapper.updateExt(eq("r1"), eq("u1"), anyString())).thenReturn(1);

        service.refreshCapabilitySnapshot("r1", "u1", Map.of(
                "role_key", "general_research",
                "allowed_tools", List.of("executePython", "queryDataset", "getStockDaily"),
                "denied_tools", List.of(),
                "tool_call_budgets", Map.of("executePython", 50, "queryDataset", 50),
                "default_tool_call_budget", 50));

        ArgumentCaptor<String> extCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).updateExt(eq("r1"), eq("u1"), extCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(extCaptor.getValue(), Map.class);
        List<?> allowed = (List<?>) ext.get("allowed_tools");
        assertTrue(allowed.contains("executePython"));
        assertTrue(allowed.contains("exportMarketHistory"));
        assertTrue(allowed.contains("getPortfolioSiloSnapshot"));
        assertTrue(allowed.contains("queryDataset"));
    }
}
