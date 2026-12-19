package world.willfrog.alphafrogmicro.frontend.model.agent;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

public record AgentRunCreateRequest(
        String message,
        Map<String, Object> context,
        AgentRunCreateConfig config,
        String idempotencyKey,
        String modelName,
        String endpointName,
        Boolean captureLlmRequests,
        String provider,
        Integer plannerCandidateCount,
        @JsonAlias("debug_mode") Boolean debugMode,
        Boolean generateArtifacts,
        @JsonProperty("stage_config_json") String stageConfigJson,
        String workspaceRestoreVersionId,
        String workspaceRestoreLogicalWorkspaceId
) {
}
