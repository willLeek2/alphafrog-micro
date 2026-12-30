package world.willfrog.agent.platform.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.backtest.BacktestSceneSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规则分仓回测：模型可见目标追加期初表单，落库的 user_goal 保持用户中文策略原文。
 */
@ExtendWith(MockitoExtension.class)
class AgentRunEventServiceBacktestModelVisibleGoalTest extends AgentRunEventServiceTestSupport {

    private static final String CHINESE_STRATEGY = "按季度把沪深300成分股等权再平衡一次。";

    @Test
    void chineseStrategyGoalIncludesFormattedInitialParamsAndLeavesStoredUserGoalUnchanged() throws Exception {
        String ext = objectMapper.writeValueAsString(extWithChineseStrategy());

        String stored = service.extractUserGoal(ext);
        String visible = service.assembleModelVisibleGoal(stored, ext);

        assertEquals(CHINESE_STRATEGY, stored);
        assertTrue(visible.startsWith(CHINESE_STRATEGY));
        assertTrue(visible.contains(BacktestSceneSupport.INITIAL_STATE_FILE));
        assertTrue(visible.contains("运行级数据集编号 1"));
        assertTrue(visible.contains("回测开始日：2020-01-01"));
        assertTrue(visible.contains("回测结束日：2024-12-31"));
        assertTrue(visible.contains("成交价口径：hl_avg"));
        assertTrue(visible.contains("佣金费率：0.00025"));
        assertTrue(visible.contains("期初现金：100000.00"));
        assertTrue(visible.contains("600000.SH 1000 股"));
        assertTrue(visible.contains("000001.OF 1000.00 份"));
        assertTrue(visible.contains("2021-06-01 金额 5000.00"));
        assertTrue(visible.contains("加现金"));
        assertEquals(CHINESE_STRATEGY, service.extractUserGoal(ext));
        assertFalse(ext.contains("【期初表单参数"));
        assertEquals(visible, service.assembleModelVisibleGoal(visible, ext));
    }

    @Test
    void assembleModelVisibleGoalLeavesNonBacktestGoalUnchanged() throws Exception {
        String ext = objectMapper.writeValueAsString(Map.of("user_goal", CHINESE_STRATEGY));
        assertEquals(CHINESE_STRATEGY, service.assembleModelVisibleGoal(CHINESE_STRATEGY, ext));
    }

    private Map<String, Object> extWithChineseStrategy() {
        Map<String, Object> listed = new LinkedHashMap<>();
        listed.put("tsCode", "600000.SH");
        listed.put("qty", 1000);
        Map<String, Object> otc = new LinkedHashMap<>();
        otc.put("tsCode", "000001.OF");
        otc.put("qty", "1000.00");
        Map<String, Object> flow = new LinkedHashMap<>();
        flow.put("date", "2021-06-01");
        flow.put("amount", "5000.00");
        flow.put("note", "加现金");
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("schemaVersion", "1");
        normalized.put("portfolioId", 123);
        normalized.put("startDate", "2020-01-01");
        normalized.put("endDate", "2024-12-31");
        normalized.put("priceMode", "hl_avg");
        normalized.put("commissionRate", "0.000250");
        normalized.put("cash", "100000.00");
        normalized.put("listedPositions", List.of(listed));
        normalized.put("otcPositions", List.of(otc));
        normalized.put("cashFlows", List.of(flow));
        Map<String, Object> dataset = new LinkedHashMap<>();
        dataset.put("normalized", normalized);
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("user_goal", CHINESE_STRATEGY);
        ext.put("context_json", Map.of("scenario", BacktestSceneSupport.SCENARIO_PORTFOLIO_RULE_BACKTEST));
        ext.put(BacktestSceneSupport.EXT_INITIAL_DATASET_KEY, dataset);
        return ext;
    }
}
