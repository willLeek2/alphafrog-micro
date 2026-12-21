package world.willfrog.alphafrogmicro.frontend.service.agent;

import world.willfrog.alphafrogmicro.common.dto.ResponseCode;

/**
 * 把智能体服务返回的失败码转成网页状态。不再根据英文句子猜测。
 */
public final class AgentStructuredRpc {

    public static final String OK = "OK";
    public static final String RUN_NOT_FOUND = "RUN_NOT_FOUND";
    public static final String ARTIFACT_NOT_FOUND = "ARTIFACT_NOT_FOUND";
    public static final String PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";
    public static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";
    public static final String PART_INDEX_OUT_OF_RANGE = "PART_INDEX_OUT_OF_RANGE";
    public static final String AGENT_PERMISSION_DENIED = "AGENT_PERMISSION_DENIED";
    public static final String AGENT_SOURCE_INVALID = "AGENT_SOURCE_INVALID";

    private AgentStructuredRpc() {
    }

    public static boolean failed(boolean success, String errorCode) {
        return !success && errorCode != null && !errorCode.isBlank() && !OK.equals(errorCode);
    }

    public static int httpStatus(String errorCode) {
        return switch (nvl(errorCode)) {
            case RUN_NOT_FOUND, ARTIFACT_NOT_FOUND -> 404;
            case PAYLOAD_TOO_LARGE -> 422;
            case INVALID_ARGUMENT, PART_INDEX_OUT_OF_RANGE, AGENT_SOURCE_INVALID -> 400;
            case AGENT_PERMISSION_DENIED -> 403;
            default -> 502;
        };
    }

    public static ResponseCode responseCode(String errorCode) {
        return switch (nvl(errorCode)) {
            case RUN_NOT_FOUND, ARTIFACT_NOT_FOUND -> ResponseCode.DATA_NOT_FOUND;
            case PAYLOAD_TOO_LARGE -> ResponseCode.BUSINESS_ERROR;
            case INVALID_ARGUMENT, PART_INDEX_OUT_OF_RANGE, AGENT_SOURCE_INVALID -> ResponseCode.PARAM_ERROR;
            case AGENT_PERMISSION_DENIED -> ResponseCode.FORBIDDEN;
            default -> ResponseCode.EXTERNAL_SERVICE_ERROR;
        };
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}
