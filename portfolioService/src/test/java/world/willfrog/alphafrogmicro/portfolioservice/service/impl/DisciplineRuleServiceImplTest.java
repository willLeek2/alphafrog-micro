package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleJson;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.RuleView;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.SaveRequest;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.TargetInput;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.VersionView;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyDefinitionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyRuleVersionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTargetPo;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyDefinitionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyRuleVersionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTargetMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DisciplineRuleServiceImplTest {

    private static final Long PORTFOLIO_ID = 7L;
    private static final Long SILO_ID = 11L;
    private static final Long RULE_ID = 101L;
    private static final Long VERSION_ID = 201L;
    private static final String USER_ID = "user-1";
    private static final String CALENDAR_JSON = """
            {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":100}
            """;
    private static final String DEVIATION_JSON = """
            {"triggerMode":"DEVIATION_THRESHOLD","deviationType":"ABSOLUTE_PERCENTAGE_POINTS",
             "deviationThreshold":3,"minTradeAmount":50}
            """;

    @Mock
    private StrategyDefinitionMapper strategyDefinitionMapper;
    @Mock
    private StrategyTargetMapper strategyTargetMapper;
    @Mock
    private StrategyRuleVersionMapper strategyRuleVersionMapper;
    @Mock
    private PortfolioSiloService siloService;

    private DisciplineRuleService service;

    @BeforeEach
    void setUp() {
        service = new DisciplineRuleServiceImpl(
                strategyDefinitionMapper, strategyTargetMapper, strategyRuleVersionMapper, siloService);
    }

    @Test
    void createWritesDefinitionTargetsVersionAndPointerInOneFlow() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyDefinitionMapper.maxRankBySiloId(SILO_ID)).thenReturn(2);
        stubInserts(RULE_ID, VERSION_ID);
        when(strategyRuleVersionMapper.maxVersionNo(RULE_ID)).thenReturn(null);

        RuleView view = service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "每周再平衡", CALENDAR_JSON, null, true, defaultTargets()));

        assertEquals(RULE_ID, view.id());
        assertEquals(SILO_ID, view.siloId());
        assertEquals(3, view.rank());
        assertEquals(VERSION_ID, view.currentVersionId());
        assertEquals(2, view.targets().size());

        ArgumentCaptor<StrategyDefinitionPo> definition = ArgumentCaptor.forClass(StrategyDefinitionPo.class);
        verify(strategyDefinitionMapper).insert(definition.capture());
        assertEquals(PORTFOLIO_ID, definition.getValue().getPortfolioId());
        assertEquals(USER_ID, definition.getValue().getUserId());
        assertEquals(SILO_ID, definition.getValue().getSiloId());
        assertEquals(CALENDAR_JSON, definition.getValue().getRuleJson());
        assertNull(definition.getValue().getRebalanceRule());
        assertEquals(Boolean.TRUE, definition.getValue().getEnabled());

        ArgumentCaptor<List<StrategyTargetPo>> targets = ArgumentCaptor.forClass(List.class);
        verify(strategyTargetMapper).insertBatch(targets.capture());
        assertEquals("DEFAULT", targets.getValue().get(0).getTargetGroup());
        assertEquals(RULE_ID, targets.getValue().get(0).getStrategyId());

        ArgumentCaptor<StrategyRuleVersionPo> version = ArgumentCaptor.forClass(StrategyRuleVersionPo.class);
        verify(strategyRuleVersionMapper).insert(version.capture());
        assertEquals(1, version.getValue().getVersionNo());
        assertEquals(RULE_ID, version.getValue().getStrategyId());
        assertTrue(version.getValue().getSnapshotJson().contains("FIXED_CALENDAR"));
        assertTrue(version.getValue().getSnapshotJson().contains("600000.SH"));

        InOrder order = inOrder(strategyDefinitionMapper, strategyTargetMapper, strategyRuleVersionMapper);
        order.verify(strategyDefinitionMapper).insert(any());
        order.verify(strategyTargetMapper).insertBatch(any());
        order.verify(strategyRuleVersionMapper).insert(any());
        order.verify(strategyDefinitionMapper).updateCurrentVersion(RULE_ID, USER_ID, VERSION_ID);
        verify(siloService, never()).getSilo(org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void createDeviationRuleRejectsTargetSumOutsideTolerance() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());

        BizException error = assertThrows(BizException.class, () -> service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "偏离", DEVIATION_JSON, 1, true,
                List.of(new TargetInput("600000.SH", "stock", new BigDecimal("50"), "DEFAULT")))));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("目标比例合计必须为 100%", error.getMessage());
        verify(strategyDefinitionMapper, never()).insert(any());
        verify(strategyRuleVersionMapper, never()).insert(any());
    }

    @Test
    void createRejectsDuplicateRankWithExactConflictMessage() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyDefinitionMapper.countBySiloIdAndRank(SILO_ID, 1, null)).thenReturn(1);

        BizException error = assertThrows(BizException.class, () -> service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "重复名次", CALENDAR_JSON, 1, true, defaultTargets())));

        assertEquals(ResponseCode.DATA_EXIST, error.getCode());
        assertEquals("同一个纪律分仓里的规则名次不能重复", error.getMessage());
        verify(strategyDefinitionMapper, never()).insert(any());
    }

    @Test
    void createRejectsBothTriggerFieldsAsFormatError() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        String both = """
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY",
                 "deviationType":"ABSOLUTE_PERCENTAGE_POINTS","deviationThreshold":1,"minTradeAmount":1}
                """;

        BizException error = assertThrows(BizException.class, () -> service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "二选一", both, 1, true, defaultTargets())));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("规则格式不正确", error.getMessage());
        verify(strategyDefinitionMapper, never()).insert(any());
        verify(strategyRuleVersionMapper, never()).insert(any());
    }

    @Test
    void createRejectsMissingSymbolTypeAsFormatError() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());

        BizException error = assertThrows(BizException.class, () -> service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "缺类别", CALENDAR_JSON, 1, true,
                List.of(new TargetInput("600000.SH", null, new BigDecimal("100"), "DEFAULT")))));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("规则格式不正确", error.getMessage());
        verify(strategyDefinitionMapper, never()).insert(any());
    }

    @Test
    void createMapsDuplicateKeyToConflict() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyDefinitionMapper.maxRankBySiloId(SILO_ID)).thenReturn(null);
        when(strategyDefinitionMapper.insert(any())).thenThrow(
                new org.springframework.dao.DuplicateKeyException("ERROR: duplicate key value violates unique constraint \"uq_strategy_definition_silo_rank\""));

        BizException error = assertThrows(BizException.class, () -> service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "并发名次", CALENDAR_JSON, null, true, defaultTargets())));

        assertEquals(ResponseCode.DATA_EXIST, error.getCode());
        assertEquals("同一个纪律分仓里的规则名次不能重复", error.getMessage());
    }

    @Test
    void updateInsertsNextVersionAndRepointsCurrentVersion() {
        StrategyDefinitionPo existing = existingRule(RULE_ID, 1, true, VERSION_ID, CALENDAR_JSON);
        when(strategyDefinitionMapper.findByIdAndUser(RULE_ID, USER_ID)).thenReturn(existing);
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyRuleVersionMapper.maxVersionNo(RULE_ID)).thenReturn(1);
        doAnswer(invocation -> {
            StrategyRuleVersionPo po = invocation.getArgument(0);
            po.setId(202L);
            return 1;
        }).when(strategyRuleVersionMapper).insert(any());

        RuleView view = service.update(RULE_ID, USER_ID, saveRequest(
                "每周再平衡", DEVIATION_JSON, 99, true, defaultTargets()));

        assertEquals(202L, view.currentVersionId());
        assertEquals(1, view.rank());
        verify(strategyDefinitionMapper).updateDisciplineFields(existing);
        verify(strategyTargetMapper).deleteByStrategyId(RULE_ID, USER_ID);
        verify(strategyTargetMapper).insertBatch(any());
        ArgumentCaptor<StrategyRuleVersionPo> version = ArgumentCaptor.forClass(StrategyRuleVersionPo.class);
        verify(strategyRuleVersionMapper).insert(version.capture());
        assertEquals(2, version.getValue().getVersionNo());
        verify(strategyDefinitionMapper).updateCurrentVersion(RULE_ID, USER_ID, 202L);
        verify(strategyDefinitionMapper, never()).updateRank(any(), any(), any());
    }

    @Test
    void updateOfUnstructuredRuleCreatesVersionOneInsteadOfForgingAheadOfTime() {
        StrategyDefinitionPo oldRule = existingRule(RULE_ID, null, true, null, "{}");
        when(strategyDefinitionMapper.findByIdAndUser(RULE_ID, USER_ID)).thenReturn(oldRule);
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyDefinitionMapper.maxRankBySiloId(SILO_ID)).thenReturn(null);
        when(strategyRuleVersionMapper.maxVersionNo(RULE_ID)).thenReturn(null);
        stubVersionInsert(VERSION_ID);

        RuleView view = service.update(RULE_ID, USER_ID, saveRequest(
                "旧策略重存", CALENDAR_JSON, null, true, defaultTargets()));

        assertEquals(1, view.rank());
        assertEquals(VERSION_ID, view.currentVersionId());
        ArgumentCaptor<StrategyRuleVersionPo> version = ArgumentCaptor.forClass(StrategyRuleVersionPo.class);
        verify(strategyRuleVersionMapper).insert(version.capture());
        assertEquals(1, version.getValue().getVersionNo());
        verify(strategyRuleVersionMapper, never()).insert(org.mockito.ArgumentMatchers.argThat(po ->
                po != null && po.getVersionNo() != null && po.getVersionNo() != 1));
    }

    @Test
    void listVersionsOfUnstructuredRuleIsEmptyAndDoesNotInsert() {
        when(strategyDefinitionMapper.findByIdAndUser(RULE_ID, USER_ID))
                .thenReturn(existingRule(RULE_ID, 1, true, null, "{}"));
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyRuleVersionMapper.listByStrategy(RULE_ID, USER_ID)).thenReturn(List.of());

        List<VersionView> versions = service.listVersions(RULE_ID, USER_ID);

        assertTrue(versions.isEmpty());
        verify(strategyRuleVersionMapper, never()).insert(any());
    }

    @Test
    void getVersionOfUnstructuredRulePromptsResave() {
        when(strategyDefinitionMapper.findByIdAndUser(RULE_ID, USER_ID))
                .thenReturn(existingRule(RULE_ID, 1, true, null, "{}"));
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyRuleVersionMapper.maxVersionNo(RULE_ID)).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.getVersion(RULE_ID, USER_ID, 1));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("请重新保存规则", error.getMessage());
        verify(strategyRuleVersionMapper, never()).insert(any());
    }

    @Test
    void getRejectsRuleThatIsNotOnTheDisciplineSilo() {
        StrategyDefinitionPo other = existingRule(RULE_ID, 1, true, VERSION_ID, CALENDAR_JSON);
        other.setSiloId(99L);
        when(strategyDefinitionMapper.findByIdAndUser(RULE_ID, USER_ID)).thenReturn(other);
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());

        BizException error = assertThrows(BizException.class, () -> service.get(RULE_ID, USER_ID));

        assertEquals(ResponseCode.DATA_NOT_FOUND, error.getCode());
        assertEquals("策略不存在", error.getMessage());
        verify(strategyTargetMapper, never()).listByStrategy(any(), any());
        verify(strategyDefinitionMapper, never()).updateDisciplineFields(any());
    }

    @Test
    void setEnabledKeepsRankAndDoesNotWriteVersion() {
        StrategyDefinitionPo existing = existingRule(RULE_ID, 4, true, VERSION_ID, CALENDAR_JSON);
        when(strategyDefinitionMapper.findByIdAndUser(RULE_ID, USER_ID)).thenReturn(existing);
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyTargetMapper.listByStrategy(RULE_ID, USER_ID)).thenReturn(List.of());

        RuleView view = service.setEnabled(RULE_ID, USER_ID, false);

        assertFalse(view.enabled());
        assertEquals(4, view.rank());
        verify(strategyDefinitionMapper).updateDisciplineFields(existing);
        verify(strategyRuleVersionMapper, never()).insert(any());
        verify(strategyDefinitionMapper, never()).updateCurrentVersion(any(), any(), any());
    }

    @Test
    void updateRanksWritesTemporaryNegativesThenFinalsIncludingDisabled() {
        StrategyDefinitionPo first = existingRule(1L, 1, true, 11L, CALENDAR_JSON);
        StrategyDefinitionPo disabled = existingRule(2L, 2, false, 12L, CALENDAR_JSON);
        StrategyDefinitionPo third = existingRule(3L, 3, true, 13L, CALENDAR_JSON);
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyDefinitionMapper.listBySiloId(SILO_ID)).thenReturn(List.of(first, disabled, third));
        when(strategyDefinitionMapper.countBySiloIdAndRank(eq(SILO_ID), any(), isNull())).thenReturn(0);
        when(strategyTargetMapper.listByStrategy(any(), eq(USER_ID))).thenReturn(List.of());

        Map<Long, Integer> ranks = new LinkedHashMap<>();
        ranks.put(1L, 3);
        ranks.put(2L, 2);
        ranks.put(3L, 1);

        List<RuleView> views = service.updateRanks(PORTFOLIO_ID, USER_ID, ranks);

        InOrder order = inOrder(strategyDefinitionMapper);
        order.verify(strategyDefinitionMapper).updateRank(1L, USER_ID, -1);
        order.verify(strategyDefinitionMapper).updateRank(2L, USER_ID, -2);
        order.verify(strategyDefinitionMapper).updateRank(3L, USER_ID, -3);
        order.verify(strategyDefinitionMapper).updateRank(1L, USER_ID, 3);
        order.verify(strategyDefinitionMapper).updateRank(2L, USER_ID, 2);
        order.verify(strategyDefinitionMapper).updateRank(3L, USER_ID, 1);
        assertEquals(List.of(1, 2, 3), views.stream().map(RuleView::rank).toList());
        assertEquals(List.of(3L, 2L, 1L), views.stream().map(RuleView::id).toList());
        assertFalse(views.get(1).enabled());
    }

    @Test
    void updateRanksRejectsDuplicateValuesWithExactConflictMessage() {
        StrategyDefinitionPo first = existingRule(1L, 1, true, 11L, CALENDAR_JSON);
        StrategyDefinitionPo second = existingRule(2L, 2, false, 12L, CALENDAR_JSON);
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());
        when(strategyDefinitionMapper.listBySiloId(SILO_ID)).thenReturn(List.of(first, second));

        BizException error = assertThrows(BizException.class,
                () -> service.updateRanks(PORTFOLIO_ID, USER_ID, Map.of(1L, 1, 2L, 1)));

        assertEquals(ResponseCode.DATA_EXIST, error.getCode());
        assertEquals("同一个纪律分仓里的规则名次不能重复", error.getMessage());
        verify(strategyDefinitionMapper, never()).updateRank(any(), any(), any());
    }

    @Test
    void createSurfacesCatalogAndOneLayerMessages() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenReturn(disciplineSilo());

        BizException indicator = assertThrows(BizException.class, () -> service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "未知指标", """
                        {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,
                         "conditionJoin":"ALL","conditions":[
                           {"indicator":"pe_ratio","operator":">","value":10}
                         ]}
                        """, 1, true, conditionedTargets())));
        assertEquals("条件只能从平台候选指标中选择", indicator.getMessage());

        BizException nested = assertThrows(BizException.class, () -> service.create(PORTFOLIO_ID, USER_ID, saveRequest(
                "嵌套", """
                        {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,
                         "conditionJoin":"ALL","conditions":[
                           {"indicator":"return_pct","operator":">","value":1,
                            "conditions":[{"indicator":"volatility","operator":">","value":1}]}
                         ]}
                        """, 1, true, conditionedTargets())));
        assertEquals("规则只支持一层条件", nested.getMessage());
        assertEquals(DisciplineRuleJson.MESSAGE_INDICATOR, indicator.getMessage());
        assertEquals(DisciplineRuleJson.MESSAGE_ONE_LAYER, nested.getMessage());
    }

    private void stubInserts(Long ruleId, Long versionId) {
        doAnswer(invocation -> {
            StrategyDefinitionPo po = invocation.getArgument(0);
            po.setId(ruleId);
            return 1;
        }).when(strategyDefinitionMapper).insert(any());
        stubVersionInsert(versionId);
    }

    private void stubVersionInsert(Long versionId) {
        doAnswer(invocation -> {
            StrategyRuleVersionPo po = invocation.getArgument(0);
            po.setId(versionId);
            return 1;
        }).when(strategyRuleVersionMapper).insert(any());
    }

    private static SaveRequest saveRequest(String name,
                                           String ruleJson,
                                           Integer rank,
                                           Boolean enabled,
                                           List<TargetInput> targets) {
        return new SaveRequest(name, "说明", ruleJson, rank, enabled, targets);
    }

    private static List<TargetInput> defaultTargets() {
        return List.of(
                new TargetInput("600000.SH", "stock", new BigDecimal("60"), "DEFAULT"),
                new TargetInput("510300.SH", "etf", new BigDecimal("40"), "DEFAULT")
        );
    }

    private static List<TargetInput> conditionedTargets() {
        return List.of(
                new TargetInput("600000.SH", "stock", new BigDecimal("100"), "ON_TRUE"),
                new TargetInput("600000.SH", "stock", new BigDecimal("100"), "ON_FALSE")
        );
    }

    private static PortfolioSiloPo disciplineSilo() {
        PortfolioSiloPo silo = new PortfolioSiloPo();
        silo.setId(SILO_ID);
        silo.setPortfolioId(PORTFOLIO_ID);
        silo.setUserId(USER_ID);
        silo.setSilo(PortfolioConstants.SILO_DISCIPLINE);
        return silo;
    }

    private static StrategyDefinitionPo existingRule(Long id,
                                                     Integer rank,
                                                     boolean enabled,
                                                     Long currentVersionId,
                                                     String ruleJson) {
        StrategyDefinitionPo po = new StrategyDefinitionPo();
        po.setId(id);
        po.setPortfolioId(PORTFOLIO_ID);
        po.setUserId(USER_ID);
        po.setName("已有规则");
        po.setRuleJson(ruleJson);
        po.setStatus("active");
        po.setExtJson("{}");
        po.setSiloId(SILO_ID);
        po.setRank(rank);
        po.setEnabled(enabled);
        po.setCurrentVersionId(currentVersionId);
        return po;
    }
}
