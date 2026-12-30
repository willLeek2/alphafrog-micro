package world.willfrog.agent.tools.registry;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void declaredToolNames_hasExactly40UniqueNames() {
        Set<String> names = AgentToolRegistry.declaredToolNames();
        assertEquals(40, names.size(), "生产声明面应保持 40 个工具名（基线 31 + 技能形态六项文件工具 + 行情历史批量导出与分仓只读快照 + 统一业务数据入口）");
        assertEquals(40, names.stream().distinct().count(), "工具名必须唯一");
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
                "loadDocument",
                "getUsMarketNews"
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
                "exportMarketHistory",
                "searchWeb",
                "spawnSubAgent",
                "waitForSubAgent"
        );
        Set<String> actual = AgentToolRegistry.namesWithCompression(AgentToolRegistry.Compression.EXCLUDED);
        assertEquals(expected, actual, "EXCLUDED 集合必须与注册表现状一致");
    }

    @Test
    void cacheSearchSet_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("searchStock", "searchFund", "searchIndex", "searchAssetInfo", "getUsMarketNews");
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
                "getSpecialAssetDaily",
                "exportMarketHistory"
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
                "searchAssetInfo",
                "getUsMarketNews",
                "queryBusinessData"
        );
        Set<String> actual = AgentToolRegistry.namesInParallelGroup(AgentToolRegistry.ParallelGroup.SEARCH);
        assertEquals(expected, actual);
    }

    @Test
    void parallelDailyGroup_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of(
                "getStockDaily",
                "getIndexDaily",
                "getExchangeAssetDaily",
                "queryBusinessData"
        );
        Set<String> actual = AgentToolRegistry.namesInParallelGroup(AgentToolRegistry.ParallelGroup.DAILY);
        assertEquals(expected, actual);
    }

    @Test
    void parallelCalendarGroup_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("isTradingDay", "queryBusinessData");
        Set<String> actual = AgentToolRegistry.namesInParallelGroup(AgentToolRegistry.ParallelGroup.CALENDAR);
        assertEquals(expected, actual);
    }

    @Test
    void parallelAdvancedGroup_matchesFrozenGroundTruth() {
        Set<String> expected = Set.of("searchIndex", "searchAssetInfo", "getExchangeAssetDaily", "queryBusinessData");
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
        assertEquals(Set.of("ragSearch", "loadDocument"),
                AgentToolRegistry.namesWithCapabilityGate(AgentToolRegistry.CapabilityGate.SMART_RETRIEVAL));
        assertEquals(Set.of("listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                AgentToolRegistry.namesWithCapabilityGate(AgentToolRegistry.CapabilityGate.SKILL_WORKSPACE));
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
                "queryMarketDb",
                "getUsMarketNews",
                "writeFile",
                "editFile",
                "deleteFile",
                "queryBusinessData",
                "exportMarketHistory",
                "getPortfolioSiloSnapshot"
        );
        assertEquals(expected, AgentToolRegistry.namesRepeatGuarded());
    }

    @Test
    void retrySafety_matchesFrozenGroundTruth() {
        assertEquals(Set.of("executePython", "queryDataset", "queryMarketDb"),
                AgentToolRegistry.namesWithRetrySafety(AgentToolRegistry.RetrySafety.IDEMPOTENT));
        assertEquals(Set.of("spawnSubAgent", "promoteDatasetToPlatform", "writeFile", "editFile", "deleteFile", "queryBusinessData"),
                AgentToolRegistry.namesWithRetrySafety(AgentToolRegistry.RetrySafety.UNSAFE));
        assertEquals(31, AgentToolRegistry.namesWithRetrySafety(AgentToolRegistry.RetrySafety.READ_ONLY).size(),
                "其余 31 个工具为 READ_ONLY");
    }

    @Test
    void creditRule_matchesFrozenGroundTruth() {
        assertEquals(Set.of("executePython"),
                AgentToolRegistry.namesWithCreditRule(AgentToolRegistry.CreditRule.EXECUTE_PYTHON));
    }

    @Test
    void weightLimitExempt_matchesFrozenGroundTruth() {
        assertEquals(Set.of("searchWeb"),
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
        assertEquals(Set.of(), AgentToolRegistry.namesCreditExempt());
        assertEquals(false, AgentToolRegistry.require("getStockDaily").creditExempt());
        assertEquals(false, AgentToolRegistry.require("searchWeb").creditExempt());
    }

    @Test
    void everyDeclaration_hasNonBlankDisplayNameAndMatchesFrozenTable() {
        Map<String, String> expected = Map.ofEntries(
                Map.entry("getStockInfo", "股票基本信息"),
                Map.entry("getStockDaily", "股票历史日线"),
                Map.entry("getStockSwIndustryInfo", "申万行业归属"),
                Map.entry("searchStock", "股票代码检索"),
                Map.entry("searchFund", "基金代码检索"),
                Map.entry("getIndexInfo", "指数基本信息"),
                Map.entry("getIndexDaily", "指数历史日线"),
                Map.entry("searchIndex", "指数代码检索"),
                Map.entry("searchAssetInfo", "资产代码检索"),
                Map.entry("getTradingDaysSummary", "交易日概览"),
                Map.entry("isTradingDay", "交易日判断"),
                Map.entry("getExchangeAssetDaily", "场内资产日线"),
                Map.entry("getOffExchangeAssetDaily", "场外基金净值"),
                Map.entry("getEtfAdj", "ETF 复权因子"),
                Map.entry("getListedAssetShareSize", "上市资产份额"),
                Map.entry("getFinancialReport", "查询财务报表"),
                Map.entry("getSpecialAssetDaily", "特殊资产日线"),
                Map.entry("ragSearch", "知识库检索"),
                Map.entry("loadDocument", "读取文档原文"),
                Map.entry("searchWeb", "网页搜索"),
                Map.entry("getUsMarketNews", "美股英文新闻"),
                Map.entry("executePython", "Python 计算与绘图"),
                Map.entry("queryDataset", "数据集 SQL 统计"),
                Map.entry("queryMarketDb", "行情库只读查表"),
                Map.entry("resolveFinanceMethods", "金融方法匹配"),
                Map.entry("loadToolGuide", "加载工具指南"),
                Map.entry("rereadToolResult", "重读工具结果"),
                Map.entry("listMyData", "查看我的数据"),
                Map.entry("promoteDatasetToPlatform", "数据集转存平台"),
                Map.entry("exportMarketHistory", "批量导出行情历史"),
                Map.entry("getPortfolioSiloSnapshot", "读取分仓估值快照"),
                Map.entry("spawnSubAgent", "派发子任务"),
                Map.entry("waitForSubAgent", "等待子任务"),
                Map.entry("listFiles", "列出文件"),
                Map.entry("readFile", "读取文件"),
                Map.entry("writeFile", "写入文件"),
                Map.entry("editFile", "替换文件文本"),
                Map.entry("deleteFile", "删除文件"),
                Map.entry("grepFiles", "检索文件内容"),
                Map.entry("queryBusinessData", "业务数据入口")
        );
        assertEquals(40, expected.size(), "冻结表应覆盖 40 个内置工具");
        assertEquals(AgentToolRegistry.declaredToolNames(), expected.keySet(), "冻结表工具名应与声明面一致");

        Set<String> seenDisplayNames = new java.util.HashSet<>();
        for (AgentToolRegistry.ToolDeclaration declaration : AgentToolRegistry.all()) {
            String displayName = declaration.displayName();
            assertTrue(displayName != null && !displayName.isBlank(),
                    declaration.name() + " 的中文短名不可为空");
            assertEquals(expected.get(declaration.name()), displayName,
                    declaration.name() + " 的中文短名必须与冻结表逐字一致");
            assertTrue(seenDisplayNames.add(displayName),
                    "中文短名不可重复: " + declaration.name() + " -> " + displayName);
            assertEquals(displayName, AgentToolRegistry.displayName(declaration.name()));
            assertEquals(displayName, AgentToolRegistry.findDisplayName(declaration.name()).orElse(null));
        }
        assertEquals(40, seenDisplayNames.size(), "40 个内置工具应各有不同的中文短名");
    }

    @Test
    void displayName_lookupReturnsFrozenNames() {
        assertEquals("网页搜索", AgentToolRegistry.displayName("searchWeb"));
        assertEquals("股票历史日线", AgentToolRegistry.displayName("getStockDaily"));
        assertNull(AgentToolRegistry.displayName("nonExistentTool"), "未登记工具返回 null");
        assertNull(AgentToolRegistry.displayName(null), "空参数返回 null");
        assertNull(AgentToolRegistry.displayName("   "), "空白参数返回 null");
        assertTrue(AgentToolRegistry.findDisplayName("nonExistentTool").isEmpty());
        assertTrue(AgentToolRegistry.findDisplayName(null).isEmpty());
    }

    @Test
    void oldConstructors_defaultDisplayNameIsNull() {
        AgentToolRegistry.ToolDeclaration declaration = new AgentToolRegistry.ToolDeclaration(
                "syntheticOldCtorDisplay",
                AgentToolRegistry.Domain.META,
                AgentToolRegistry.CapabilityGate.NONE,
                AgentToolRegistry.Compression.ELIGIBLE,
                null,
                AgentToolRegistry.CacheFamily.NONE,
                Set.of(),
                AgentToolRegistry.BatchCountKeys.NONE,
                AgentToolRegistry.CanonicalSpec.NONE,
                "SyntheticTools");
        assertNull(declaration.displayName(), "旧构造器未配置中文短名时应为 null");
    }

    @Test
    void withDisplayName_setsNameAndPreservesOtherFields() {
        AgentToolRegistry.ToolDeclaration base = new AgentToolRegistry.ToolDeclaration(
                "syntheticWithDisplay",
                AgentToolRegistry.Domain.META,
                AgentToolRegistry.CapabilityGate.NONE,
                AgentToolRegistry.Compression.ELIGIBLE,
                null,
                AgentToolRegistry.CacheFamily.INFO,
                Set.of(AgentToolRegistry.ParallelGroup.SEARCH),
                AgentToolRegistry.BatchCountKeys.QUERY,
                AgentToolRegistry.CanonicalSpec.NONE,
                "SyntheticTools",
                Set.of(AgentToolRegistry.Dependency.MARKET_STOCK))
                .withRepeatGuarded(true)
                .withRetrySafety(AgentToolRegistry.RetrySafety.READ_ONLY);
        AgentToolRegistry.ToolDeclaration renamed = base.withDisplayName("  合成工具  ");
        assertEquals("合成工具", renamed.displayName(), "中文短名应去掉首尾空白");
        assertEquals(base.name(), renamed.name());
        assertEquals(base.domain(), renamed.domain());
        assertEquals(base.capabilityGate(), renamed.capabilityGate());
        assertEquals(base.compression(), renamed.compression());
        assertEquals(base.compressionExemptionReason(), renamed.compressionExemptionReason());
        assertEquals(base.cacheFamily(), renamed.cacheFamily());
        assertEquals(base.parallelGroups(), renamed.parallelGroups());
        assertEquals(base.batchCountKeys(), renamed.batchCountKeys());
        assertEquals(base.canonicalSpec(), renamed.canonicalSpec());
        assertEquals(base.beanClassName(), renamed.beanClassName());
        assertEquals(base.dependencies(), renamed.dependencies());
        assertEquals(base.executionMode(), renamed.executionMode());
        assertEquals(base.jobKind(), renamed.jobKind());
        assertEquals(base.concurrencyThrottled(), renamed.concurrencyThrottled());
        assertEquals(base.repeatGuarded(), renamed.repeatGuarded());
        assertEquals(base.retrySafety(), renamed.retrySafety());
        assertEquals(base.creditRule(), renamed.creditRule());
        assertEquals(base.weightLimitExempt(), renamed.weightLimitExempt());
        assertEquals(base.creditExempt(), renamed.creditExempt());
        assertFalse(renamed.displayName().isBlank());
        assertNull(base.withDisplayName("   ").displayName(), "纯空白中文短名按 null 处理");
        assertNull(base.withDisplayName(null).displayName());

        AgentToolRegistry.ToolDeclaration direct = new AgentToolRegistry.ToolDeclaration(
                "syntheticDirectDisplay",
                AgentToolRegistry.Domain.META,
                AgentToolRegistry.CapabilityGate.NONE,
                AgentToolRegistry.Compression.ELIGIBLE,
                null,
                AgentToolRegistry.CacheFamily.NONE,
                Set.of(),
                AgentToolRegistry.BatchCountKeys.NONE,
                AgentToolRegistry.CanonicalSpec.NONE,
                "SyntheticTools",
                Set.of(),
                "直接中文名");
        assertEquals("直接中文名", direct.displayName(), "带中文短名的兼容构造器应生效");
    }
}
