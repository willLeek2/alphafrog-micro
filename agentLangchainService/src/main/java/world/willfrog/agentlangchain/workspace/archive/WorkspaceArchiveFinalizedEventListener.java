package world.willfrog.agentlangchain.workspace.archive;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.event.AgentRunFinalizedEvent;

@Component
@ConditionalOnExpression("${agent.langchain.provider.enabled:false} and ${agent.workspace.archive-enabled:false}")
@RequiredArgsConstructor
@Slf4j
public class WorkspaceArchiveFinalizedEventListener {

    private final WorkspaceArchiveOrchestrator orchestrator;

    @EventListener
    public void onRunFinalized(AgentRunFinalizedEvent event) {
        orchestrator.onRunFinalized(event);
    }
}
