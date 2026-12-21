package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class AnswerDeltaModelRoutingTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void openRouter_createAnswerDeltaStream_onlyWhenScopeOpenAndUsesAttemptScopedCallId() {
        AgentContext.setRunId("run-or");
        AgentContext.setUserId("user-1");
        AgentContext.setPhase("summarizing");
        AgentContext.setStage("final_answer");
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        OpenRouterProviderRoutedChatModel model = new OpenRouterProviderRoutedChatModel(
                new ObjectMapper(), "https://openrouter.ai/api/v1", "key", Map.of(),
                "deepseek/deepseek-v4.1-flash-1017", 0.7D, 1024, List.of("deepseek"),
                mock(RawHttpLogger.class), mock(AgentRunObservabilityService.class),
                mock(OpenRouterCostService.class), eventService, "openrouter",
                mock(AgentLlmLocalConfigLoader.class), mock(LangchainLlmLatencyWindow.class));

        // 作用域关闭时返回 null，不产生任何实时推送
        AnswerDeltaStream closed = ReflectionTestUtils.invokeMethod(model, "createAnswerDeltaStream", "trace-1", 1);
        assertNull(closed);

        AgentContext.openAnswerStreamScope();
        AnswerDeltaStream first = ReflectionTestUtils.invokeMethod(model, "createAnswerDeltaStream", "trace-1", 1);
        assertNotNull(first);
        first.accept("最终回答段落");
        first.finish();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> firstPayload = ArgumentCaptor.forClass(Map.class);
        verify(eventService).publishLiveOnly(eq("run-or"), eq("ANSWER_DELTA"), firstPayload.capture());
        assertEquals("trace-1", firstPayload.getValue().get("llm_call_id"));
        assertEquals(0, firstPayload.getValue().get("chunk_index"));
        assertEquals("最终回答段落", firstPayload.getValue().get("delta"));
        assertEquals("summarizing", firstPayload.getValue().get("phase"));
        assertEquals("final_answer", firstPayload.getValue().get("stage"));

        AnswerDeltaStream retried = ReflectionTestUtils.invokeMethod(model, "createAnswerDeltaStream", "trace-1", 2);
        assertNotNull(retried);
        retried.accept("重新生成的正文");
        retried.finish();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> secondPayload = ArgumentCaptor.forClass(Map.class);
        verify(eventService, org.mockito.Mockito.times(2))
                .publishLiveOnly(eq("run-or"), eq("ANSWER_DELTA"), secondPayload.capture());
        Map<String, Object> retryFrame = secondPayload.getAllValues().get(1);
        assertEquals("trace-1-a2", retryFrame.get("llm_call_id"));
        assertEquals(0, retryFrame.get("chunk_index"));
    }

    @Test
    void dashScope_streamingPath_neverPublishesAnswerDeltaEvenInFinalAnswerScope() throws Exception {
        AgentContext.setRunId("run-ds");
        AgentContext.setUserId("user-1");
        AgentContext.setPhase("summarizing");
        AgentContext.setStage("final_answer");
        AgentContext.openAnswerStreamScope();

        String sse = "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"content\":\"最终回答正文\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            AgentRunEventService eventService = mock(AgentRunEventService.class);
            DashScopeChatModel model = new DashScopeChatModel(
                    new ObjectMapper(),
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "key",
                    "qwen-plus",
                    0.6D,
                    1024,
                    mock(RawHttpLogger.class),
                    mock(AgentRunObservabilityService.class),
                    "dashscope",
                    true,
                    mock(AgentLlmLocalConfigLoader.class),
                    eventService,
                    mock(LangchainLlmLatencyWindow.class));
            ChatRequest request = ChatRequest.builder()
                    .messages(List.of(new UserMessage("hello")))
                    .build();
            model.doChat(request);

            verify(eventService, never()).publishLiveOnly(anyString(), eq("ANSWER_DELTA"), any());
            ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
            verify(eventService, org.mockito.Mockito.atLeastOnce()).append(anyString(), anyString(),
                    eventTypeCaptor.capture(), any());
            for (String type : eventTypeCaptor.getAllValues()) {
                assertEquals(false, "ANSWER_DELTA".equals(type),
                        "DashScope path must not emit ANSWER_DELTA");
            }
        } finally {
            server.stop(0);
        }
    }
}
