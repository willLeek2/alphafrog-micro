package world.willfrog.alphafrogmicro.frontend.model.agent;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

public record AgentRunCreateRequest(
        String message,
        Map<String, Object> context,
        AgentRunCreateConfig config,
        @JsonAlias("idempotency_key") String idempotencyKey,
        @JsonAlias("model_name") String modelName,
        @JsonAlias("endpoint_name") String endpointName,
        @JsonAlias("capture_llm_requests") Boolean captureLlmRequests,
        String provider,
        @JsonAlias("planner_candidate_count") Integer plannerCandidateCount,
        @JsonAlias("debug_mode") Boolean debugMode,
        @JsonAlias("generate_artifacts") Boolean generateArtifacts,
        @JsonProperty("stage_config_json") String stageConfigJson,
        @JsonAlias("workspace_restore_version_id") String workspaceRestoreVersionId,
        @JsonAlias("workspace_restore_logical_workspace_id") String workspaceRestoreLogicalWorkspaceId
) {
}
