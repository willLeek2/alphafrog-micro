package world.willfrog.alphafrogmicro.portfolioservice.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.RuleView;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.SaveRequest;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.TargetView;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.VersionView;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.handler.GlobalExceptionHandler;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DisciplineRuleHttpTest {

    private static final Long PORTFOLIO_ID = 7L;
    private static final Long RULE_ID = 101L;
    private static final String USER_ID = "user-1";

    private DisciplineRuleService ruleService;
    private DisciplineCheckService checkService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ruleService = mock(DisciplineRuleService.class);
        checkService = mock(DisciplineCheckService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new DisciplineRuleController(ruleService, checkService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void createForwardsPathHeaderAndBodyToRuleService() throws Exception {
        when(ruleService.create(eq(PORTFOLIO_ID), eq(USER_ID), any())).thenReturn(sampleRule());

        mockMvc.perform(post("/api/portfolios/7/discipline-rules")
                        .header("X-User-Id", USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"每周再平衡","description":"说明",
                                 "ruleJson":"{\\"triggerMode\\":\\"FIXED_CALENDAR\\"}","rank":3,"enabled":true,
                                 "targets":[{"symbol":"600000.SH","symbolType":"stock","targetWeight":60,"targetGroup":"DEFAULT"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(101))
                .andExpect(jsonPath("$.data.siloId").value(11))
                .andExpect(jsonPath("$.data.rank").value(3))
                .andExpect(jsonPath("$.data.targets[0].symbol").value("600000.SH"));

        ArgumentCaptor<SaveRequest> captor = ArgumentCaptor.forClass(SaveRequest.class);
        verify(ruleService).create(eq(PORTFOLIO_ID), eq(USER_ID), captor.capture());
        SaveRequest request = captor.getValue();
        assertEquals("每周再平衡", request.name());
        assertEquals(3, request.rank());
        assertEquals(true, request.enabled());
        assertEquals("600000.SH", request.targets().get(0).symbol());
        assertEquals(new BigDecimal("60"), request.targets().get(0).targetWeight());
    }

    @Test
    void listUsesPortfolioFromPathAndUserFromHeader() throws Exception {
        when(ruleService.list(PORTFOLIO_ID, USER_ID)).thenReturn(List.of(sampleRule()));

        mockMvc.perform(get("/api/portfolios/7/discipline-rules").header("X-User-Id", USER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(101));
        verify(ruleService).list(PORTFOLIO_ID, USER_ID);
    }

    @Test
    void getRejectsRuleThatBelongsToAnotherPortfolio() throws Exception {
        when(ruleService.get(RULE_ID, USER_ID)).thenReturn(sampleRule(9L));

        mockMvc.perform(get("/api/portfolios/7/discipline-rules/101").header("X-User-Id", USER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("策略不存在"));
        verify(ruleService, never()).update(any(), any(), any());
    }

    @Test
    void setEnabledForwardsBooleanAndKeepsRank() throws Exception {
        when(ruleService.get(RULE_ID, USER_ID)).thenReturn(sampleRule());
        when(ruleService.setEnabled(RULE_ID, USER_ID, false)).thenReturn(sampleRule());

        mockMvc.perform(patch("/api/portfolios/7/discipline-rules/101/enabled")
                        .header("X-User-Id", USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        verify(ruleService).setEnabled(RULE_ID, USER_ID, false);
    }

    @Test
    void updateRanksForwardsWholeGroupMap() throws Exception {
        when(ruleService.updateRanks(eq(PORTFOLIO_ID), eq(USER_ID), any())).thenReturn(List.of(sampleRule()));

        mockMvc.perform(put("/api/portfolios/7/discipline-rules:ranks")
                        .header("X-User-Id", USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"id\":101,\"rank\":2},{\"id\":102,\"rank\":1}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Map<Long, Integer>> captor = ArgumentCaptor.forClass(Map.class);
        verify(ruleService).updateRanks(eq(PORTFOLIO_ID), eq(USER_ID), captor.capture());
        assertEquals(2, captor.getValue().get(101L));
        assertEquals(1, captor.getValue().get(102L));
    }

    @Test
    void listVersionsForwardsRuleIdAfterPortfolioCheck() throws Exception {
        when(ruleService.get(RULE_ID, USER_ID)).thenReturn(sampleRule());
        when(ruleService.listVersions(RULE_ID, USER_ID)).thenReturn(List.of(
                new VersionView(201L, RULE_ID, 1, "{\"rule\":{}}", null)));

        mockMvc.perform(get("/api/portfolios/7/discipline-rules/101/versions").header("X-User-Id", USER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].versionNo").value(1))
                .andExpect(jsonPath("$.data[0].snapshotJson").value("{\"rule\":{}}"));
    }

    @Test
    void checkOnceForwardsPathAndHeaderAndReturnsEvents() throws Exception {
        StrategyTriggerEventPo event = new StrategyTriggerEventPo();
        event.setId(9L);
        event.setCheckBatchId("batch-1");
        event.setStrategyId(RULE_ID);
        event.setFired(false);
        event.setReasonCode("CALENDAR_NOT_DUE");
        SiloSnapshot after = SiloSnapshot.builder().portfolioId(PORTFOLIO_ID).silo("DISCIPLINE")
                .cashBalance(new BigDecimal("100")).build();
        when(checkService.checkOnce(PORTFOLIO_ID, USER_ID))
                .thenReturn(new DisciplineCheckResult("batch-1", List.of(event), after));

        mockMvc.perform(post("/api/portfolios/7/discipline-rules:check-once").header("X-User-Id", USER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkBatchId").value("batch-1"))
                .andExpect(jsonPath("$.data.events[0].reasonCode").value("CALENDAR_NOT_DUE"))
                .andExpect(jsonPath("$.data.after.silo").value("DISCIPLINE"));
        verify(checkService).checkOnce(PORTFOLIO_ID, USER_ID);
    }

    @Test
    void listTriggerEventsReturnsNewestFirstPage() throws Exception {
        StrategyTriggerEventPo event = new StrategyTriggerEventPo();
        event.setId(9L);
        event.setCheckBatchId("batch-1");
        event.setPortfolioId(PORTFOLIO_ID);
        event.setReasonCode("CALENDAR_NOT_DUE");
        when(checkService.listTriggerEvents(PORTFOLIO_ID, USER_ID, 1, 20)).thenReturn(PageResult.<StrategyTriggerEventPo>builder()
                .items(List.of(event))
                .total(1)
                .page(1)
                .size(20)
                .build());

        mockMvc.perform(get("/api/portfolios/7/discipline-rules:trigger-events").header("X-User-Id", USER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].checkBatchId").value("batch-1"))
                .andExpect(jsonPath("$.data.items[0].reasonCode").value("CALENDAR_NOT_DUE"));
        verify(checkService).listTriggerEvents(PORTFOLIO_ID, USER_ID, 1, 20);
    }

    @Test
    void missingUserHeaderReturnsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/portfolios/7/discipline-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("未登录或用户不存在"));
        verify(ruleService, never()).list(any(), any());
    }

    @Test
    void serviceBizExceptionIsReturnedWithItsCode() throws Exception {
        when(ruleService.create(eq(PORTFOLIO_ID), eq(USER_ID), any()))
                .thenThrow(new BizException(ResponseCode.DATA_EXIST, DisciplineRuleService.MESSAGE_RANK_DUPLICATE));

        mockMvc.perform(post("/api/portfolios/7/discipline-rules")
                        .header("X-User-Id", USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"重复名次\",\"ruleJson\":\"{}\",\"targets\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("同一个纪律分仓里的规则名次不能重复"));
    }

    private static RuleView sampleRule() {
        return sampleRule(PORTFOLIO_ID);
    }

    private static RuleView sampleRule(Long portfolioId) {
        return new RuleView(
                RULE_ID, portfolioId, 11L, USER_ID, "每周再平衡", "说明",
                "{\"triggerMode\":\"FIXED_CALENDAR\"}", 3, true, 201L,
                List.of(new TargetView(1L, "600000.SH", "stock", new BigDecimal("60"), "DEFAULT")),
                null, null);
    }
}
