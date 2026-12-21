package world.willfrog.alphafrogmicro.frontend.model.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentMessageSendRequestTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void readsDebugModeFromSnakeCaseField() throws Exception {
        AgentMessageSendRequest request = objectMapper.readValue(
                "{\"content\":\"hi\",\"debug_mode\":true}",
                AgentMessageSendRequest.class);
        assertEquals("hi", request.content());
        assertTrue(request.debugMode());
    }
}
