package world.willfrog.agent.tools.registry;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AgentToolRegistry 单一声明源契约测试。
 *
 * <p>本测试把注册表的当前内容「冻住」：任何新增、删除、重分类只要与下方硬编码集合不一致
 * 就会失败，迫使改动方显式更新契约并评审影响面。</p>
 */
class AgentToolRegistryContractTest {

    @Test
    void declaredToolNames_hasExactly31UniqueNames() {
        Set<String> names = AgentToolRegistry.declaredToolNames();
        // 需求 06 拆 executeQuery 为 queryDataset + queryMarketDb，30 -> 31；
        // 需求 05 删 checkParallelLimits 后回到 30。
        assertEquals(31, names.size(), "生产声明面应保持 31 个工具名");
        assertEquals(31, names.stream().distinct().count(), "工具名必须唯一");
    }

    @Test
    void declaredToolNames_containsD06SubAgentControls() {
        Set<String> names = AgentToolRegistry.declaredToolNames();
        assertTrue(names.contains("spawnSubAgent"), "D06 必须登记 spawnSubAgent");
        assertTrue(names.contains("waitForSubAgent"), "D06 必须登记 waitForSubAgent");
    }

    @Test
    void everyExemptEntry_hasNonBlankReason() {
        for (AgentToolRegistry.ToolDeclaration declaration : AgentToolRegistry.all()) {
            if (declaration.compression() == AgentToolRegistry.Compression.EXEMPT) {
                String reason = declaration.compressionExemptionReason();
                assertTrue(reason != null && !reason.isBlank(),
                        declaration.name() + " 的 EXEMPT 理由不可为空");
            }
        }
    }

    @Test
    void eligibleSet_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of(
                "getStockInfo",
                "getStockDaily",
                "searchStock",
                "searchFund",
                "getIndexInfo",
                "getIndexDaily",
                "searchIndex",
                "searchAssetInfo",
                "getTradingDaysSummary",
                "isTradingDay",
                "getExchangeAssetDaily",
                "getOffExchangeAssetDaily",
                "getEtfAdj",
                "getListedAssetShareSize",
                "getFinancialReport",
                "getSpecialAssetDaily",
                "ragSearch",
                "loadDocument"
        );
        Set<String> actual = AgentToolRegistry.namesWithCompression(AgentToolRegistry.Compression.ELIGIBLE);
        assertEquals(expected, actual, "ELIGIBLE 集合必须与注册表现状一致");
    }

    @Test
    void excludedSet_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of(
                "executePython",
                "queryDataset",
                "queryMarketDb",
                "searchWeb",
                "spawnSubAgent",
                "waitForSubAgent"
        );
        Set<String> actual = AgentToolRegistry.namesWithCompression(AgentToolRegistry.Compression.EXCLUDED);
        assertEquals(expected, actual, "EXCLUDED 集合必须与注册表现状一致");
    }

    @Test
    void cacheSearchSet_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("searchStock", "searchFund", "searchIndex", "searchAssetInfo");
        Set<String> actual = AgentToolRegistry.namesInCacheFamily(AgentToolRegistry.CacheFamily.SEARCH);
        assertEquals(expected, actual);
    }

    @Test
    void cacheInfoSet_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("getStockInfo", "getIndexInfo");
        Set<String> actual = AgentToolRegistry.namesInCacheFamily(AgentToolRegistry.CacheFamily.INFO);
        assertEquals(expected, actual);
    }

    @Test
    void cacheDatasetSet_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of(
                "getStockDaily",
                "getIndexDaily",
                "getExchangeAssetDaily",
                "getOffExchangeAssetDaily",
                "getListedAssetShareSize",
                "getEtfAdj",
                "getSpecialAssetDaily"
        );
        Set<String> actual = AgentToolRegistry.namesInCacheFamily(AgentToolRegistry.CacheFamily.DATASET);
        assertEquals(expected, actual);
    }

    @Test
    void parallelSearchGroup_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of(
                "getStockInfo",
                "getStockSwIndustryInfo",
                "searchStock",
                "searchFund",
                "getIndexInfo",
                "searchIndex",
                "searchAssetInfo"
        );
        Set<String> actual = AgentToolRegistry.namesInParallelGroup(AgentToolRegistry.ParallelGroup.SEARCH);
        assertEquals(expected, actual);
    }

    @Test
    void parallelDailyGroup_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of(
                "getStockDaily",
                "getIndexDaily",
                "getExchangeAssetDaily"
        );
        Set<String> actual = AgentToolRegistry.namesInParallelGroup(AgentToolRegistry.ParallelGroup.DAILY);
        assertEquals(expected, actual);
    }

    @Test
    void parallelCalendarGroup_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("isTradingDay");
        Set<String> actual = AgentToolRegistry.namesInParallelGroup(AgentToolRegistry.ParallelGroup.CALENDAR);
        assertEquals(expected, actual);
    }

    @Test
    void parallelAdvancedGroup_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("searchIndex", "searchAssetInfo", "getExchangeAssetDaily");
        Set<String> actual = AgentToolRegistry.namesInParallelGroup(AgentToolRegistry.ParallelGroup.ADVANCED);
        assertEquals(expected, actual);
    }

    @Test
    void batchQueryKeys_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("searchStock", "searchFund", "searchIndex", "searchAssetInfo");
        Set<String> actual = AgentToolRegistry.namesWithBatchCountKeys(AgentToolRegistry.BatchCountKeys.QUERY);
        assertEquals(expected, actual);
    }

    @Test
    void batchTsCodeKeys_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("getStockDaily", "getIndexDaily", "getExchangeAssetDaily");
        Set<String> actual = AgentToolRegistry.namesWithBatchCountKeys(AgentToolRegistry.BatchCountKeys.TS_CODE);
        assertEquals(expected, actual);
    }

    @Test
    void batchDatesKeys_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("isTradingDay");
        Set<String> actual = AgentToolRegistry.namesWithBatchCountKeys(AgentToolRegistry.BatchCountKeys.DATES);
        assertEquals(expected, actual);
    }

    @Test
    void canonicalMarketAdvanced_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("searchIndex", "searchAssetInfo", "getExchangeAssetDaily");
        Set<String> actual = AgentToolRegistry.namesWithCanonicalSpec(AgentToolRegistry.CanonicalSpec.MARKET_ADVANCED);
        assertEquals(expected, actual);
    }

    @Test
    void canonicalParallelLimits_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("checkParallelLimits");
        Set<String> actual = AgentToolRegistry.namesWithCanonicalSpec(AgentToolRegistry.CanonicalSpec.PARALLEL_LIMITS);
        assertEquals(expected, actual);
    }

    @Test
    void canonicalManualFinance_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("resolveFinanceMethods");
        Set<String> actual = AgentToolRegistry.namesWithCanonicalSpec(AgentToolRegistry.CanonicalSpec.MANUAL_FINANCE);
        assertEquals(expected, actual);
    }

    @Test
    void canonicalManualSubAgent_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("spawnSubAgent", "waitForSubAgent");
        Set<String> actual = AgentToolRegistry.namesWithCanonicalSpec(
                AgentToolRegistry.CanonicalSpec.MANUAL_SUB_AGENT);
        assertEquals(expected, actual);
    }

    @Test
    void capabilityGates_matchFrozenGroundTruth() {
        assertEquals(Set.of("searchWeb"),
                AgentToolRegistry.namesWithCapabilityGate(AgentToolRegistry.CapabilityGate.WEB_SEARCH));
        assertEquals(Set.of("executePython"),
                AgentToolRegistry.namesWithCapabilityGate(AgentToolRegistry.CapabilityGate.CODE_INTERPRETER));
        assertEquals(Set.of("getEtfAdj"),
                AgentToolRegistry.namesWithCapabilityGate(AgentToolRegistry.CapabilityGate.ADJ_FACTOR));
    }

    @Test
    void require_onUnknownName_throws() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> AgentToolRegistry.require("nonExistentTool"));
        assertTrue(ex.getMessage().contains("nonExistentTool"));
    }

    @Test
    void asyncJobTools_matchFrozenGroundTruth() {
        // 子运行内联改造起 spawnSubAgent 在父节点的模型回合事务里直接创建子 Run，当场返回 ACCEPTED，
        // 不再是异步作业；waitForSubAgent 仍要等子 Run 的外部结果，继续留在异步作业里。
        // 本次改造 promoteDatasetToPlatform 改为内联，由工具侧先查再登记吸收重复调用。
        // 需求 06 拆分后 queryDataset（进程内 DuckDB）与 queryMarketDb（只读行情库）都同步内联执行，
        // 不再走沙箱异步作业。
        Set<String> expected = Set.of("executePython", "waitForSubAgent");
        Set<String> actual = AgentToolRegistry.namesWithExecutionMode(
                AgentToolRegistry.ExecutionMode.ASYNC_JOB);
        assertEquals(expected, actual, "本次改造起异步作业是两个：executePython 与等待子运行");
    }

    @Test
    void promoteDatasetToPlatform_isInlineTool() {
        assertEquals(AgentToolRegistry.ExecutionMode.INLINE,
                AgentToolRegistry.executionMode("promoteDatasetToPlatform"),
                "本次改造登记数据对象改为工具侧先查再登记，在当前节点线程内联完成");
    }

    @Test
    void spawnSubAgent_isInlineTool() {
        assertEquals(AgentToolRegistry.ExecutionMode.INLINE,
                AgentToolRegistry.executionMode("spawnSubAgent"),
                "创建子 Run 必须在父节点的模型回合事务里当场完成");
    }

    @Test
    void queryDatasetAndQueryMarketDb_areInline() {
        assertEquals(AgentToolRegistry.ExecutionMode.INLINE,
                AgentToolRegistry.executionMode("queryDataset"),
                "queryDataset 在进程内 DuckDB 同步执行，不进等待组");
        assertEquals(AgentToolRegistry.ExecutionMode.INLINE,
                AgentToolRegistry.executionMode("queryMarketDb"),
                "queryMarketDb 在只读行情库同步执行，不进等待组");
    }

    @Test
    void unknownToolIsTreatedAsInline() {
        assertEquals(AgentToolRegistry.ExecutionMode.INLINE,
                AgentToolRegistry.executionMode("nonExistentTool"),
                "未登记工具不按异步作业处理，执行层会把它当一次失败结果");
    }

    @Test
    void concurrencyThrottled_matchesFrozenGroundTruth() {
        assertEquals(Set.of("executePython"), AgentToolRegistry.namesConcurrencyThrottled());
    }

    @Test
    void repeatGuarded_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of(
                "getStockInfo",
                "getStockDaily",
                "searchStock",
                "searchFund",
                "getIndexInfo",
                "getIndexDaily",
                "searchIndex",
                "searchAssetInfo",
                "getTradingDaysSummary",
                "isTradingDay",
                "getExchangeAssetDaily",
                "getOffExchangeAssetDaily",
                "getEtfAdj",
                "getListedAssetShareSize",
                "getFinancialReport",
                "queryDataset",
                "queryMarketDb"
        );
        assertEquals(expected, AgentToolRegistry.namesRepeatGuarded());
    }

    @Test
    void retrySafety_matchesFrozenGroundTruth() {
        assertEquals(Set.of("executePython", "queryDataset", "queryMarketDb"),
                AgentToolRegistry.namesWithRetrySafety(AgentToolRegistry.RetrySafety.IDEMPOTENT));
        assertEquals(Set.of("spawnSubAgent", "promoteDatasetToPlatform"),
                AgentToolRegistry.namesWithRetrySafety(AgentToolRegistry.RetrySafety.UNSAFE));
        assertEquals(26, AgentToolRegistry.namesWithRetrySafety(AgentToolRegistry.RetrySafety.READ_ONLY).size(),
                "其余 26 个工具为 READ_ONLY");
    }

    @Test
    void creditRule_matchesFrozenGroundTruth() {
        assertEquals(Set.of("executePython"),
                AgentToolRegistry.namesWithCreditRule(AgentToolRegistry.CreditRule.EXECUTE_PYTHON));
    }

    @Test
    void weightLimitExempt_matchesFrozenGroundTruth() {
        assertEquals(Set.of("searchWeb", "checkParallelLimits"),
                AgentToolRegistry.namesWeightLimitExempt());
    }

    @Test
    void oldTenArgConstructor_defaultsGovernanceMembers() {
        AgentToolRegistry.ToolDeclaration declaration = new AgentToolRegistry.ToolDeclaration(
                "syntheticOldCtor",
                AgentToolRegistry.Domain.META,
                AgentToolRegistry.CapabilityGate.NONE,
                AgentToolRegistry.Compression.ELIGIBLE,
                null,
                AgentToolRegistry.CacheFamily.NONE,
                Set.of(),
                AgentToolRegistry.BatchCountKeys.NONE,
                AgentToolRegistry.CanonicalSpec.NONE,
                "SyntheticTools");
        assertEquals(false, declaration.concurrencyThrottled());
        assertEquals(false, declaration.repeatGuarded());
        assertEquals(AgentToolRegistry.RetrySafety.UNSAFE, declaration.retrySafety());
        assertEquals(AgentToolRegistry.CreditRule.DEFAULT, declaration.creditRule());
        assertEquals(false, declaration.weightLimitExempt());
        assertEquals(false, declaration.creditExempt());
        assertEquals(AgentToolRegistry.ExecutionMode.INLINE, declaration.executionMode());
    }

    @Test
    void creditExempt_matchesFrozenGroundTruth() {
        assertEquals(Set.of("checkParallelLimits"), AgentToolRegistry.namesCreditExempt());
        assertEquals(true, AgentToolRegistry.require("checkParallelLimits").creditExempt());
        assertEquals(false, AgentToolRegistry.require("getStockDaily").creditExempt());
    }
}
