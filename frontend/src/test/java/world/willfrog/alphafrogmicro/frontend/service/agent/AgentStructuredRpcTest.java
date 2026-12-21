package world.willfrog.alphafrogmicro.frontend.service.agent;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentStructuredRpcTest {

    @Test
    void mapsKnownCodesWithoutReadingEnglishSentences() {
        assertTrue(AgentStructuredRpc.failed(false, "RUN_NOT_FOUND"));
        assertFalse(AgentStructuredRpc.failed(true, "OK"));
        assertEquals(404, AgentStructuredRpc.httpStatus("ARTIFACT_NOT_FOUND"));
        assertEquals(422, AgentStructuredRpc.httpStatus("PAYLOAD_TOO_LARGE"));
        assertEquals(400, AgentStructuredRpc.httpStatus("PART_INDEX_OUT_OF_RANGE"));
        assertEquals(400, AgentStructuredRpc.httpStatus("AGENT_SOURCE_INVALID"));
        assertEquals(403, AgentStructuredRpc.httpStatus("AGENT_PERMISSION_DENIED"));
        assertEquals(ResponseCode.DATA_NOT_FOUND, AgentStructuredRpc.responseCode("RUN_NOT_FOUND"));
        assertEquals(ResponseCode.BUSINESS_ERROR, AgentStructuredRpc.responseCode("PAYLOAD_TOO_LARGE"));
        assertEquals(ResponseCode.PARAM_ERROR, AgentStructuredRpc.responseCode("AGENT_SOURCE_INVALID"));
        assertEquals(ResponseCode.FORBIDDEN, AgentStructuredRpc.responseCode("AGENT_PERMISSION_DENIED"));
    }
}
