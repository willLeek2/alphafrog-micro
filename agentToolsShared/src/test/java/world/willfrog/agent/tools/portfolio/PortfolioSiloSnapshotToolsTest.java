package world.willfrog.agent.tools.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.alphafrogmicro.portfolio.idl.GetPortfolioRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioDubboService;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.SiloMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.ValuationPositionMessage;
import world.willfrog.alphafrogmicro.portfolioservice.PortfolioRpcMarkers;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PortfolioSiloSnapshotToolsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clear() {
        AgentContext.clear();
    }

    @Test
    void returnsCashAndPositionsFromSiloList() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any(GetPortfolioRequest.class)))
                .thenReturn(PortfolioMessage.newBuilder().setId(9).setUserId("user-1").build());
        when(dubbo.listPortfolioSilos(any(ListPortfolioSilosRequest.class)))
                .thenReturn(ListPortfolioSilosResponse.newBuilder()
                        .addItems(SiloMessage.newBuilder()
                                .setPortfolioId(9)
                                .setSilo("MANUAL")
                                .setCurrency("CNY")
                                .setCashBalance("1000.00")
                                .setMarketValue("2500.00")
                                .setNetValue("3500.00")
                                .setValuationDate("2024-01-02")
                                .addPositions(ValuationPositionMessage.newBuilder()
                                        .setSymbol("600519.SH")
                                        .setSymbolType("STOCK")
                                        .setQuantity("10")
                                        .setLastPrice("250.00")
                                        .setMarketValue("2500.00")
                                        .build())
                                .build())
                        .build());
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "20240102"));
        assertTrue(root.path("ok").asBoolean());
        assertEquals("1000.00", root.path("data").path("cash_balance").asText());
        assertEquals("600519.SH", root.path("data").path("positions").get(0).path("ts_code").asText());
        assertEquals("250.00", root.path("data").path("positions").get(0).path("price").asText());
        assertEquals("2024-01-02", root.path("data").path("as_of_date").asText());
        assertEquals("STOCK", root.path("data").path("positions").get(0).path("symbol_type").asText());
        verify(dubbo).listPortfolioSilos(any(ListPortfolioSilosRequest.class));
    }

    @Test
    void missingSiloReturnsSiloNotFound() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenReturn(PortfolioMessage.newBuilder().setId(9).build());
        when(dubbo.listPortfolioSilos(any())).thenReturn(ListPortfolioSilosResponse.newBuilder()
                .addItems(SiloMessage.newBuilder().setSilo("MANUAL").setValuationDate("2024-01-02").build())
                .build());
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);
        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "DISCIPLINE", "2024-01-02"));
        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_SILO_NOT_FOUND", root.path("error").path("code").asText());
    }

    @Test
    void invalidDateReturnsDateInvalid() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, mock(PortfolioDubboService.class));
        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "2024/01/02"));
        assertEquals("SNAPSHOT_DATE_INVALID", root.path("error").path("code").asText());
    }

    @Test
    void emptySiloListReturnsDateNoValuation() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenReturn(PortfolioMessage.newBuilder().setId(9).build());
        when(dubbo.listPortfolioSilos(any())).thenReturn(ListPortfolioSilosResponse.getDefaultInstance());
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_DATE_NO_VALUATION", root.path("error").path("code").asText());
    }

    @Test
    void blankValuationDateReturnsDateNoValuation() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenReturn(PortfolioMessage.newBuilder().setId(9).build());
        when(dubbo.listPortfolioSilos(any())).thenReturn(ListPortfolioSilosResponse.newBuilder()
                .addItems(SiloMessage.newBuilder().setSilo("MANUAL").setValuationDate("").build())
                .build());
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_DATE_NO_VALUATION", root.path("error").path("code").asText());
    }

    @Test
    void getPortfolioBiz404KeepsPortfolioNotFound() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenThrow(new RpcException(RpcException.BIZ_EXCEPTION,
                PortfolioRpcMarkers.formatBizPayload(404, "组合不存在或已归档")));
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "DISCIPLINE", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_PORTFOLIO_NOT_FOUND", root.path("error").path("code").asText());
    }

    @Test
    void getPortfolioTransportFailureReturnsDownstreamUnavailable() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenThrow(new RpcException("timeout waiting for provider"));
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "DISCIPLINE", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_DOWNSTREAM_UNAVAILABLE", root.path("error").path("code").asText());
    }

    @Test
    void listSilosTransportFailureReturnsDownstreamUnavailable() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenReturn(PortfolioMessage.newBuilder().setId(9).build());
        when(dubbo.listPortfolioSilos(any())).thenThrow(new RpcException("network disconnected"));
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_DOWNSTREAM_UNAVAILABLE", root.path("error").path("code").asText());
        assertEquals("2024-01-02", root.path("error").path("details").path("asOfDate").asText());
    }

    @Test
    void listSilosBiz404ReturnsPortfolioNotFound() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenReturn(PortfolioMessage.newBuilder().setId(9).build());
        when(dubbo.listPortfolioSilos(any())).thenThrow(new RpcException(RpcException.BIZ_EXCEPTION,
                PortfolioRpcMarkers.formatBizPayload(404, "组合不存在或已归档")));
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "DISCIPLINE", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_PORTFOLIO_NOT_FOUND", root.path("error").path("code").asText());
    }

    @Test
    void listSilosBiz400ReturnsDateNoValuation() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenReturn(PortfolioMessage.newBuilder().setId(9).build());
        when(dubbo.listPortfolioSilos(any())).thenThrow(new RpcException(RpcException.BIZ_EXCEPTION,
                PortfolioRpcMarkers.formatBizPayload(400, "日期格式应为 yyyy-MM-dd")));
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_DATE_NO_VALUATION", root.path("error").path("code").asText());
    }

    @Test
    void listSilosBiz422ReturnsDateNoValuation() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioDubboService dubbo = mock(PortfolioDubboService.class);
        when(dubbo.getPortfolio(any())).thenReturn(PortfolioMessage.newBuilder().setId(9).build());
        when(dubbo.listPortfolioSilos(any())).thenThrow(new RpcException(RpcException.BIZ_EXCEPTION,
                PortfolioRpcMarkers.formatBizPayload(422, "CONTENT_CHANGED", "估值已变化，请刷新后重新确认")));
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, dubbo);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_DATE_NO_VALUATION", root.path("error").path("code").asText());
    }

    @Test
    void unwiredDubboReturnsDownstreamUnavailable() throws Exception {
        AgentContext.setUserId("user-1");
        PortfolioSiloSnapshotTools tools = new PortfolioSiloSnapshotTools(objectMapper, null);

        JsonNode root = objectMapper.readTree(tools.getPortfolioSiloSnapshot("9", "MANUAL", "2024-01-02"));

        assertFalse(root.path("ok").asBoolean());
        assertEquals("SNAPSHOT_DOWNSTREAM_UNAVAILABLE", root.path("error").path("code").asText());
        assertEquals("2024-01-02", root.path("error").path("details").path("asOfDate").asText());
    }

    @Test
    void classDoesNotDependOnTradeOrCashFlowServices() {
        for (Field field : PortfolioSiloSnapshotTools.class.getDeclaredFields()) {
            String typeName = field.getType().getName();
            assertFalse(typeName.contains("TradeService"), field.getName());
            assertFalse(typeName.contains("CashFlowService"), field.getName());
        }
    }
}
