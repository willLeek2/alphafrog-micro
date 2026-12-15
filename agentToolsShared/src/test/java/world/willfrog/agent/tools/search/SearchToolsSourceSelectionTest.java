package world.willfrog.agent.tools.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.agent.platform.prompt.PromptRunSelection;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchCitation;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchHit;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResultOrigin;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.RuntimeCallContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SearchToolsSourceSelectionTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void prepareArgumentsCarriesAllowedSourcesAndPrefetchDocTypes() {
        AgentContext.setRunId("run-1");
        AgentContext.setWebSearchSources(List.of("external_info"));
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));
        SearchTools tools = new SearchTools(objectMapper);

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        WebSearchRequest request = prepared.request();
        assertEquals(List.of("external_info"), request.getAllowedSourcesList());
        assertEquals(List.of("announcement"), request.getRagPrefetchDocTypesList());
        assertFalse(request.getSkipRagPrefetch());
    }

    @Test
    void prepareArgumentsSkipsPrefetchWhenSmartRetrievalDisabled() {
        AgentContext.setRunId("run-1");
        AgentContext.setWebSearchSources(List.of("external_info"));
        SearchTools tools = new SearchTools(objectMapper);

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        WebSearchRequest request = prepared.request();
        assertEquals(List.of("external_info"), request.getAllowedSourcesList());
        assertTrue(request.getRagPrefetchDocTypesList().isEmpty());
        assertTrue(request.getSkipRagPrefetch());
    }

    @Test
    void prepareArgumentsRespectsExplicitSkipRagPrefetch() {
        AgentContext.setRunId("run-1");
        AgentContext.setWebSearchSources(List.of("external_info"));
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));
        SearchTools tools = new SearchTools(objectMapper);

        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, true, null, null, 5);

        WebSearchRequest request = prepared.request();
        assertTrue(request.getSkipRagPrefetch());
        assertTrue(request.getRagPrefetchDocTypesList().isEmpty());
    }

    @Test
    void searchWebPreparedFailsClosedWithoutAllowedSources() throws Exception {
        AgentContext.setRunId("run-1");
        SearchTools tools = new SearchTools(objectMapper);
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        ReflectionTestUtils.setField(tools, "externalInfoDubboService", service);
        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        String output = tools.searchWebPrepared(prepared);

        JsonNode root = objectMapper.readTree(output);
        assertFalse(root.path("ok").asBoolean(true));
        assertEquals("CAPABILITY_DISABLED", root.path("error").path("code").asText());
        verifyNoInteractions(service);
    }

    @Test
    void searchWebResultsAndCitationsIncludeSourceIdentity() throws Exception {
        AgentContext.setRunId("run-1");
        AgentContext.setUserId("user-1");
        AgentContext.setWebSearchSources(List.of("external_info"));
        SearchTools tools = new SearchTools(objectMapper);
        AgentPromptTextReader reader = mock(AgentPromptTextReader.class);
        AgentPromptTextReader.RootPrompts prompts = mock(AgentPromptTextReader.RootPrompts.class);
        when(prompts.context()).thenReturn(RuntimeCallContext.newBuilder().setCurrentRunId("run-1").build());
        PromptRunSelection selection = mock(PromptRunSelection.class);
        when(selection.racingSelection()).thenReturn(PromptSelection.getDefaultInstance());
        when(prompts.selection()).thenReturn(selection);
        when(reader.current()).thenReturn(prompts);
        ReflectionTestUtils.setField(tools, "promptReader", reader);
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.webSearch(any(WebSearchRequest.class))).thenReturn(WebSearchResponse.newBuilder()
                .setOk(true)
                .setResultOrigin(WebSearchResultOrigin.WEB_SEARCH_RESULT_RUNTIME_DATA)
                .addHits(WebSearchHit.newBuilder().setTitle("标题").setUrl("https://example.com/a")
                        .setSnippet("摘要").setSource("example.com"))
                .addCitations(WebSearchCitation.newBuilder().setIndex(1)
                        .setUrl("https://example.com/a").setTitle("标题"))
                .build());
        ReflectionTestUtils.setField(tools, "externalInfoDubboService", service);
        SearchTools.PreparedSearchArguments prepared = tools.prepareArguments(
                "query", null, null, null, false, false, null, null, 5);

        String output = tools.searchWebPrepared(prepared);

        JsonNode root = objectMapper.readTree(output);
        assertTrue(root.path("ok").asBoolean());
        JsonNode hit = root.path("data").path("hits").get(0);
        assertEquals("external_info", hit.path("source_id").asText());
        assertEquals("外部资讯搜索", hit.path("source_name").asText());
        JsonNode citation = root.path("data").path("citations").get(0);
        assertEquals("external_info", citation.path("source_id").asText());
        assertEquals("外部资讯搜索", citation.path("source_name").asText());
    }
}
