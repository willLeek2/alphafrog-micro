package world.willfrog.agentlangchain.facade;

/**
 * 把本服务自己抛出的业务失败收成返回码。网站只读这些码，不再根据英文句子判断。
 */
final class AgentFacadeFailures {

    static final String OK = "OK";
    static final String RUN_NOT_FOUND = "RUN_NOT_FOUND";
    static final String ARTIFACT_NOT_FOUND = "ARTIFACT_NOT_FOUND";
    static final String PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";
    static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";
    static final String PART_INDEX_OUT_OF_RANGE = "PART_INDEX_OUT_OF_RANGE";
    static final String AGENT_PERMISSION_DENIED = "AGENT_PERMISSION_DENIED";
    static final String AGENT_SOURCE_INVALID = "AGENT_SOURCE_INVALID";

    record Failure(String code, String message) {
    }

    private AgentFacadeFailures() {
    }

    static Failure classifyOrRethrow(RuntimeException error) {
        if (error instanceof world.willfrog.agent.platform.capability.AgentPermissionDeniedException denied) {
            return new Failure(AGENT_PERMISSION_DENIED, denied.getMessage() == null || denied.getMessage().isBlank()
                    ? "当前角色无权使用这些参数" : denied.getMessage());
        }
        if (error instanceof world.willfrog.agent.platform.capability.AgentSourceInvalidException sourceInvalid) {
            return new Failure(AGENT_SOURCE_INVALID,
                    sourceInvalid.getMessage() == null || sourceInvalid.getMessage().isBlank()
                            ? "来源选择不合法" : sourceInvalid.getMessage());
        }
        String msg = error == null || error.getMessage() == null ? "" : error.getMessage().toLowerCase();
        if (msg.contains("agent_permission_denied")) {
            return new Failure(AGENT_PERMISSION_DENIED,
                    error.getMessage() == null || error.getMessage().isBlank()
                            ? "当前角色无权使用这些参数" : error.getMessage());
        }
        if (msg.contains("agent_source_invalid")) {
            return new Failure(AGENT_SOURCE_INVALID,
                    error.getMessage() == null || error.getMessage().isBlank()
                            ? "来源选择不合法" : error.getMessage());
        }
        if (msg.contains("run not found")) {
            return new Failure(RUN_NOT_FOUND, "运行不存在");
        }
        if (msg.contains("artifact too large")) {
            return new Failure(PAYLOAD_TOO_LARGE, "内容过大，无法一次下载");
        }
        if (msg.contains("artifact not found") || msg.contains("artifact source not found")) {
            return new Failure(ARTIFACT_NOT_FOUND, "产物不存在");
        }
        if (msg.contains("part_index") || msg.contains("out of range") || msg.contains("has no parts")) {
            return new Failure(PART_INDEX_OUT_OF_RANGE, "分片编号超出范围");
        }
        if (error instanceof IllegalArgumentException) {
            return new Failure(INVALID_ARGUMENT, "参数不合法");
        }
        throw error;
    }
}
