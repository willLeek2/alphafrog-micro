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
    void declaredToolNames_hasExactly32UniqueNames() {
        // 需求 01 第七步 P9/P19 演示补丁新增 getPlatformClock 与 executeSandboxEcho 两个演示工具，
        // 演示分支不合并回 v1.5；本分支上的声明面是 32 个。
        Set<String> names = AgentToolRegistry.declaredToolNames();
        assertEquals(32, names.size(), "演示分支的声明面应为 32 个工具名");
        assertEquals(32, names.stream().distinct().count(), "工具名必须唯一");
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
                "executeQuery",
                "searchWeb",
                "spawnSubAgent",
                "waitForSubAgent",
                "executeSandboxEcho"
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
        // 演示分支在三个之外再加一个演示用的异步沙箱工具 executeSandboxEcho。
        Set<String> expected = Set.of("executePython", "executeQuery", "waitForSubAgent", "executeSandboxEcho");
        Set<String> actual = AgentToolRegistry.namesWithExecutionMode(
                AgentToolRegistry.ExecutionMode.ASYNC_JOB);
        assertEquals(expected, actual, "演示分支的异步作业是四个：两个沙箱工具、等待子运行与演示回显工具");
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
    void unknownToolIsTreatedAsInline() {
        assertEquals(AgentToolRegistry.ExecutionMode.INLINE,
                AgentToolRegistry.executionMode("nonExistentTool"),
                "未登记工具不按异步作业处理，执行层会把它当一次失败结果");
    }
}
