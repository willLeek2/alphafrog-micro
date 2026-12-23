package world.willfrog.alphafrogmicro.portfolioservice.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineExecutionResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineLedgerService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineOrderCommand;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.handler.GlobalExceptionHandler;
import world.willfrog.alphafrogmicro.portfolioservice.service.impl.DisciplineLedgerServiceImpl;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DisciplineLedgerInternalHttpTest {

    private final DisciplineLedgerService ledgerService = mock(DisciplineLedgerService.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new DisciplineLedgerInternalController(ledgerService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void portfolioComesFromThePathAndUserFromTheHeaderAndEverythingElseFromTheBody() throws Exception {
        DisciplineExecutionResult result = new DisciplineExecutionResult(
                List.of(new DisciplineExecutionResult.OrderResult("r1", true, null, null, 99L, new BigDecimal("900.00"))),
                null);
        when(ledgerService.executeOrders(any())).thenReturn(result);

        mockMvc.perform(post("/internal/portfolios/1/discipline-orders")
                        .header("X-User-Id", "u")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"silo":"DISCIPLINE","checkBatchId":"batch-1","triggerEventId":"event-1",
                                 "ruleId":"rule-1","ruleVersion":"3",
                                 "orders":[{"clientOrderRef":"r1","symbol":"600000","symbolType":"stock","side":"BUY",
                                             "quantity":100,"price":9,"tradeDate":"2024-01-05","note":"规则买入"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.orders[0].clientOrderRef").value("r1"))
                .andExpect(jsonPath("$.data.orders[0].executed").value(true))
                .andExpect(jsonPath("$.data.orders[0].tradeId").value(99))
                .andExpect(jsonPath("$.data.orders[0].cashAfter").value(900.00));

        ArgumentCaptor<DisciplineOrderCommand> command = ArgumentCaptor.forClass(DisciplineOrderCommand.class);
        verify(ledgerService).executeOrders(command.capture());
        DisciplineOrderCommand sent = command.getValue();
        assertEquals(1L, sent.portfolioId());
        assertEquals("u", sent.userId());
        assertEquals("DISCIPLINE", sent.silo());
        assertEquals("batch-1", sent.checkBatchId());
        assertEquals("event-1", sent.triggerEventId());
        assertEquals("rule-1", sent.ruleId());
        assertEquals("3", sent.ruleVersion());
        assertEquals(1, sent.orders().size());
        DisciplineOrderCommand.Order order = sent.orders().get(0);
        assertEquals("600000", order.symbol());
        assertEquals("stock", order.symbolType());
        assertEquals("BUY", order.side());
        assertEquals(new BigDecimal("100"), order.quantity());
        assertEquals(new BigDecimal("9"), order.price());
        assertEquals("2024-01-05", order.tradeDate());
    }

    @Test
    void ledgerErrorsAreReturnedWithTheirCodeAndNothingIsWritten() throws Exception {
        when(ledgerService.executeOrders(any()))
                .thenThrow(new BizException(ResponseCode.DATA_EXIST, DisciplineLedgerServiceImpl.DUPLICATE_BATCH_MESSAGE));

        mockMvc.perform(post("/internal/portfolios/1/discipline-orders")
                        .header("X-User-Id", "u")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"silo\":\"DISCIPLINE\",\"checkBatchId\":\"batch-1\",\"orders\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(DisciplineLedgerServiceImpl.DUPLICATE_BATCH_MESSAGE));
    }

    @Test
    void theControllerOnlyExistsWhenTheInstanceRunsInsideALane() {
        try (AnnotationConfigApplicationContext withoutLane = contextWithLaneVariable(null)) {
            assertNull(withoutLane.getBeanProvider(DisciplineLedgerInternalController.class).getIfAvailable(),
                    "主测试环境和生产没有泳道变量，不应装配这个控制器");
        }
        try (AnnotationConfigApplicationContext emptyLane = contextWithLaneVariable("")) {
            assertNull(emptyLane.getBeanProvider(DisciplineLedgerInternalController.class).getIfAvailable(),
                    "泳道变量为空串也不装配");
        }
        try (AnnotationConfigApplicationContext inLane = contextWithLaneVariable("lane-p01-silo-01")) {
            assertNotNull(inLane.getBean(DisciplineLedgerInternalController.class));
        }
    }

    private static AnnotationConfigApplicationContext contextWithLaneVariable(String value) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        if (value != null) {
            context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("test-lane", Map.of("AF_LANE_TRAFFIC_SCOPE_ID", value)));
        }
        context.registerBean(DisciplineLedgerService.class, () -> mock(DisciplineLedgerService.class));
        context.register(DisciplineLedgerInternalController.class);
        context.refresh();
        return context;
    }
}
