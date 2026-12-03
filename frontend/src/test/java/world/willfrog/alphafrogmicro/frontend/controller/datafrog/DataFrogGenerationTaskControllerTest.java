package world.willfrog.alphafrogmicro.frontend.controller.datafrog;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import world.willfrog.datafrog.idl.CreateGenerationTaskRequest;
import world.willfrog.datafrog.idl.CreateGenerationTaskResponse;
import world.willfrog.datafrog.idl.GenerationTaskService;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DataFrogGenerationTaskControllerTest {

    @Test
    void createAndGetRejectMissingAuthorization() throws Exception {
        DataFrogGenerationTaskController controller = new DataFrogGenerationTaskController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertEquals(401, controller.create(request, Map.of()).getStatusCode().value());
        assertEquals(401, controller.get(request, "task-1").getStatusCode().value());
    }

    @Test
    void createForwardsBearerTokenAndBodyFields() throws Exception {
        DataFrogGenerationTaskController controller = new DataFrogGenerationTaskController();
        GenerationTaskService service = mock(GenerationTaskService.class);
        when(service.createGenerationTask(any())).thenAnswer(invocation -> {
            CreateGenerationTaskRequest proto = invocation.getArgument(0);
            assertEquals("session-token", proto.getSessionToken());
            assertEquals("alpha-demo", proto.getTargetObjectName());
            assertEquals("req-1", proto.getClientRequestId());
            assertTrue(proto.getSpecJson().contains("timeout_seconds"));
            return CreateGenerationTaskResponse.newBuilder().setTaskId("task-1").build();
        });
        controller.setGenerationTaskService(service);
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.addHeader("Authorization", "Bearer session-token");
        ResponseEntity<?> response = controller.create(http, Map.of(
                "target_object_name", "alpha-demo",
                "spec_json", "{\"instruction\":\"ping\",\"timeout_seconds\":60}",
                "client_request_id", "req-1"));
        assertEquals(200, response.getStatusCode().value());
    }
}
