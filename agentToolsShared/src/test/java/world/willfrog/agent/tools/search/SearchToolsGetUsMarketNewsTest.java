package world.willfrog.agent.tools.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.MarketNewsItemMessage;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SearchToolsGetUsMarketNewsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void getUsMarketNews_requiresTickersOrTags() throws Exception {
        SearchTools tools = new SearchTools(objectMapper);
        JsonNode root = objectMapper.readTree(tools.getUsMarketNews(null, "  ", null, null, 5));
        assertEquals(false, root.path("ok").asBoolean());
        assertEquals("INVALID_ARGUMENT", root.path("error").path("code").asText());
    }

    @Test
    void getUsMarketNews_passesTickersAndTagsToDubbo() throws Exception {
        ExternalInfoDubboService dubbo = mock(ExternalInfoDubboService.class);
        when(dubbo.getTodayMarketNews(any())).thenReturn(GetTodayMarketNewsResponse.newBuilder()
                .setProvider("local_us_market_news")
                .addData(MarketNewsItemMessage.newBuilder()
                        .setId("42")
                        .setTimestamp("2024-06-01T14:30:00Z")
                        .setTitle("Apple earnings")
                        .setCategory("EARNINGS")
                        .build())
                .build());
        SearchTools tools = new SearchTools(objectMapper);
        ReflectionTestUtils.setField(tools, "externalInfoDubboService", dubbo);

        JsonNode root = objectMapper.readTree(tools.getUsMarketNews("AAPL.US", "earnings", "20240601", "20240602", 8));
        assertEquals(true, root.path("ok").asBoolean());
        assertEquals("42", root.path("data").path("items").get(0).path("id").asText());

        ArgumentCaptor<GetTodayMarketNewsRequest> captor = ArgumentCaptor.forClass(GetTodayMarketNewsRequest.class);
        verify(dubbo).getTodayMarketNews(captor.capture());
        assertEquals(List.of("AAPL.US"), captor.getValue().getTickersList());
        assertEquals(List.of("earnings"), captor.getValue().getTagsList());
        assertEquals(8, captor.getValue().getLimit());
        assertTrue(captor.getValue().getStartPublishedDate().startsWith("2024-06-01"));
        assertTrue(captor.getValue().getEndPublishedDate().startsWith("2024-06-02T23:59:59"));
    }

    @Test
    void getUsMarketNews_isoDateEndCoversWholeUtcDay() throws Exception {
        ExternalInfoDubboService dubbo = mock(ExternalInfoDubboService.class);
        when(dubbo.getTodayMarketNews(any())).thenReturn(GetTodayMarketNewsResponse.newBuilder().build());
        SearchTools tools = new SearchTools(objectMapper);
        ReflectionTestUtils.setField(tools, "externalInfoDubboService", dubbo);

        tools.getUsMarketNews("AAPL.US", null, "2024-06-02", "2024-06-02", 5);
        ArgumentCaptor<GetTodayMarketNewsRequest> captor = ArgumentCaptor.forClass(GetTodayMarketNewsRequest.class);
        verify(dubbo).getTodayMarketNews(captor.capture());
        assertEquals("2024-06-02T00:00:00Z", captor.getValue().getStartPublishedDate());
        assertEquals("2024-06-02T23:59:59.999999999Z", captor.getValue().getEndPublishedDate());
    }

    @Test
    void getUsMarketNews_compactDateAndLocalDateTimeUseUtcDayBounds() throws Exception {
        ExternalInfoDubboService dubbo = mock(ExternalInfoDubboService.class);
        when(dubbo.getTodayMarketNews(any())).thenReturn(GetTodayMarketNewsResponse.newBuilder().build());
        SearchTools tools = new SearchTools(objectMapper);
        ReflectionTestUtils.setField(tools, "externalInfoDubboService", dubbo);

        tools.getUsMarketNews("AAPL.US", null, "20240602", "20240602", 5);
        ArgumentCaptor<GetTodayMarketNewsRequest> compact = ArgumentCaptor.forClass(GetTodayMarketNewsRequest.class);
        verify(dubbo).getTodayMarketNews(compact.capture());
        assertEquals("2024-06-02T00:00:00Z", compact.getValue().getStartPublishedDate());
        assertEquals("2024-06-02T23:59:59.999999999Z", compact.getValue().getEndPublishedDate());

        tools.getUsMarketNews("AAPL.US", null, "2024-06-02T00:00:00", "2024-06-02T00:00:00", 5);
        ArgumentCaptor<GetTodayMarketNewsRequest> local = ArgumentCaptor.forClass(GetTodayMarketNewsRequest.class);
        verify(dubbo, org.mockito.Mockito.times(2)).getTodayMarketNews(local.capture());
        GetTodayMarketNewsRequest localReq = local.getAllValues().get(1);
        assertEquals("2024-06-02T00:00:00Z", localReq.getStartPublishedDate());
        assertEquals("2024-06-02T00:00:00Z", localReq.getEndPublishedDate());
    }

    @Test
    void getUsMarketNews_invalidDateReturnsParameterError() throws Exception {
        SearchTools tools = new SearchTools(objectMapper);
        JsonNode root = objectMapper.readTree(tools.getUsMarketNews("AAPL.US", null, "not-a-date", null, 5));
        assertEquals(false, root.path("ok").asBoolean());
        assertEquals("INVALID_ARGUMENT", root.path("error").path("code").asText());
    }
}
