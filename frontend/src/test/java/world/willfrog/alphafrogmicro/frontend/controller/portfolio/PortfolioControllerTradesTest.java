package world.willfrog.alphafrogmicro.frontend.controller.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.portfolio.idl.AutoDepositMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioDubboService;
import world.willfrog.alphafrogmicro.portfolio.idl.TradeMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesCreateRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesCreateResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdateTradeRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeAutoDeposit;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 网站网关把组合服务返回的成交消息转成给页面的 HTTP 返回时，自动补记的入金要带出去：
 * 新增和修改两条保存路都带上，没有补记时为空。字段名按页面接入的写法（autoDeposit.amount / currency / flowId）。
 */
@ExtendWith(MockitoExtension.class)
class PortfolioControllerTradesTest {

    @Mock
    private AuthService authService;
    @Mock
    private PortfolioDubboService portfolioDubboService;

    private PortfolioController controller;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        controller = new PortfolioController(authService);
        ReflectionTestUtils.setField(controller, "portfolioDubboService", portfolioDubboService);
        User user = new User();
        user.setUserId(7L);
        when(authService.getUserByUsername("alice")).thenReturn(user);
    }

    @Test
    void createReturnsTheAutoDepositFromTheServiceMessage() throws Exception {
        when(portfolioDubboService.tradesCreate(any(TradesCreateRequest.class))).thenReturn(TradesCreateResponse.newBuilder()
                .addItems(saved(9L, true))
                .addItems(saved(10L, false))
                .build());

        ResponseWrapper<List<TradeResponse>> response = controller.createTrades(authentication(), 1L, buyRequest());

        TradeAutoDeposit autoDeposit = response.getData().get(0).getAutoDeposit();
        assertEquals(0, new BigDecimal("1000.000000").compareTo(autoDeposit.getAmount()));
        assertEquals("CNY", autoDeposit.getCurrency());
        assertEquals(55L, autoDeposit.getFlowId());
        // 没有补记的成交，页面上按空处理。
        assertNull(response.getData().get(1).getAutoDeposit());
        String json = objectMapper.writeValueAsString(response.getData().get(0));
        assertTrue(json.contains("\"autoDeposit\":{\"amount\":1000.000000,\"currency\":\"CNY\",\"flowId\":55}"), json);
    }

    @Test
    void updateReturnsTheAutoDepositFromTheServiceMessage() {
        when(portfolioDubboService.updateTrade(any(UpdateTradeRequest.class))).thenReturn(saved(9L, true));

        ResponseWrapper<TradeResponse> response = controller.updateTrade(authentication(), 1L, 9L, buyItem());

        assertEquals(0, new BigDecimal("1000.000000").compareTo(response.getData().getAutoDeposit().getAmount()));
        assertEquals(55L, response.getData().getAutoDeposit().getFlowId());
    }

    @Test
    void noAutoDepositInTheMessageLeavesTheFieldEmpty() {
        when(portfolioDubboService.tradesCreate(any(TradesCreateRequest.class))).thenReturn(TradesCreateResponse.newBuilder()
                .addItems(saved(10L, false))
                .build());

        ResponseWrapper<List<TradeResponse>> response = controller.createTrades(authentication(), 1L, buyRequest());

        assertNull(response.getData().get(0).getAutoDeposit());
    }

    private static Authentication authentication() {
        Authentication authentication = org.mockito.Mockito.mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("alice");
        return authentication;
    }

    private static TradeCreateRequest buyRequest() {
        TradeCreateRequest request = new TradeCreateRequest();
        request.setItems(List.of(buyItem()));
        return request;
    }

    private static TradeCreateItem buyItem() {
        TradeCreateItem item = new TradeCreateItem();
        item.setSymbol("510300.SH");
        item.setSymbolType("etf");
        item.setEventType("BUY");
        item.setQuantity(new BigDecimal("100"));
        item.setPrice(new BigDecimal("10"));
        item.setTradeDate("2024-01-03");
        return item;
    }

    /** 组合服务写出的成交消息；topUp 为 true 时带自动补记那一段（和组合服务侧的写法一致）。 */
    private static TradeMessage saved(long id, boolean topUp) {
        TradeMessage.Builder builder = TradeMessage.newBuilder()
                .setId(id).setPortfolioId(1L).setSymbol("510300.SH").setSymbolType("etf").setEventType("BUY")
                .setQuantity("100").setPrice("10").setTradeDate("2024-01-03").setCurrency("CNY").setSilo("MANUAL");
        if (topUp) {
            builder.setAutoDeposit(AutoDepositMessage.newBuilder()
                    .setAmount("1000.000000").setCurrency("CNY").setFlowId(55L).build());
        }
        return builder.build();
    }
}
