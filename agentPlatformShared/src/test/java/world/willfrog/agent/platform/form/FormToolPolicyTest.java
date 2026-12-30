package world.willfrog.agent.platform.form;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技能形态工具白名单冻结断言（恰好 9 个成员、29 个旧工具均不在内）与允许工具交集规则。
 */
class FormToolPolicyTest {

    private static final List<String> EXPECTED_WHITELIST = List.of(
            "executePython", "searchWeb",
            "listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles",
            "queryBusinessData");

    private static final List<String> EXPECTED_FILE_TOOLS = List.of(
            "listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles");

    private static final List<String> EXPECTED_EXCLUSIVE_TOOLS = List.of(
            "listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles",
            "queryBusinessData");

    private static final List<String> EXPECTED_BASE_TOOLS = List.of("executePython", "searchWeb");

    /**
     * AgentToolRegistry 基线 31 个工具中除两个基础工具外的 29 个旧工具，全部不应进入技能白名单。
     */
    private static final List<String> OLD_TOOLS = List.of(
            "getStockInfo", "getStockDaily", "getStockSwIndustryInfo", "searchStock", "searchFund",
            "getIndexInfo", "getIndexDaily", "searchIndex", "searchAssetInfo", "getTradingDaysSummary",
            "isTradingDay", "getExchangeAssetDaily", "getOffExchangeAssetDaily", "getEtfAdj",
            "getListedAssetShareSize", "getFinancialReport", "getSpecialAssetDaily", "ragSearch",
            "loadDocument", "getUsMarketNews", "queryDataset", "queryMarketDb", "resolveFinanceMethods",
            "loadToolGuide", "rereadToolResult", "listMyData", "promoteDatasetToPlatform",
            "spawnSubAgent", "waitForSubAgent");

    @Test
    void skillToolWhitelistIsFrozenAtExactlyNineMembersInOrder() {
        assertEquals(9, FormToolPolicy.SKILL_TOOL_WHITELIST.size());
        assertEquals(EXPECTED_WHITELIST, new ArrayList<>(FormToolPolicy.SKILL_TOOL_WHITELIST));
        assertThrows(UnsupportedOperationException.class,
                () -> FormToolPolicy.SKILL_TOOL_WHITELIST.add("queryMarketDb"));
    }

    @Test
    void allTwentyNineOldToolsAreAbsentFromWhitelist() {
        assertEquals(29, OLD_TOOLS.size());
        assertEquals(29, new LinkedHashSet<>(OLD_TOOLS).size());
        for (String tool : OLD_TOOLS) {
            assertFalse(FormToolPolicy.SKILL_TOOL_WHITELIST.contains(tool), tool);
        }
    }

    @Test
    void fileToolsExclusiveToolsAndBaseToolsPartitionWhitelist() {
        assertEquals(6, FormToolPolicy.SKILL_WORKSPACE_FILE_TOOLS.size());
        assertEquals(EXPECTED_FILE_TOOLS, new ArrayList<>(FormToolPolicy.SKILL_WORKSPACE_FILE_TOOLS));
        assertEquals(7, FormToolPolicy.SKILL_EXCLUSIVE_TOOLS.size());
        assertEquals(EXPECTED_EXCLUSIVE_TOOLS, new ArrayList<>(FormToolPolicy.SKILL_EXCLUSIVE_TOOLS));
        assertEquals(2, FormToolPolicy.SKILL_BASE_TOOLS.size());
        assertEquals(EXPECTED_BASE_TOOLS, new ArrayList<>(FormToolPolicy.SKILL_BASE_TOOLS));
        assertThrows(UnsupportedOperationException.class,
                () -> FormToolPolicy.SKILL_WORKSPACE_FILE_TOOLS.add("x"));
        assertThrows(UnsupportedOperationException.class,
                () -> FormToolPolicy.SKILL_EXCLUSIVE_TOOLS.add("x"));
        assertThrows(UnsupportedOperationException.class,
                () -> FormToolPolicy.SKILL_BASE_TOOLS.add("x"));

        assertTrue(FormToolPolicy.SKILL_EXCLUSIVE_TOOLS.containsAll(FormToolPolicy.SKILL_WORKSPACE_FILE_TOOLS));
        Set<String> exclusiveDifference = new LinkedHashSet<>(FormToolPolicy.SKILL_EXCLUSIVE_TOOLS);
        exclusiveDifference.removeAll(FormToolPolicy.SKILL_WORKSPACE_FILE_TOOLS);
        assertEquals(Set.of("queryBusinessData"), exclusiveDifference);

        Set<String> union = new LinkedHashSet<>(FormToolPolicy.SKILL_BASE_TOOLS);
        union.addAll(FormToolPolicy.SKILL_EXCLUSIVE_TOOLS);
        assertEquals(FormToolPolicy.SKILL_TOOL_WHITELIST, union);
        for (String tool : FormToolPolicy.SKILL_BASE_TOOLS) {
            assertFalse(FormToolPolicy.SKILL_EXCLUSIVE_TOOLS.contains(tool), tool);
        }
    }

    @Test
    void legacyAndUnknownModeReturnSnapshotAllowedToolsAsIs() {
        Map<String, Object> snapshot = snapshotWithAllowed(List.of("b", "a", "b"));
        assertEquals(List.of("b", "a", "b"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_LEGACY_ALL_TOOLS, snapshot));
        assertEquals(List.of("b", "a", "b"),
                FormToolPolicy.intersectAllowedTools(null, snapshot));
        assertEquals(List.of("b", "a", "b"),
                FormToolPolicy.intersectAllowedTools("UNKNOWN_MODE", snapshot));
        assertEquals(List.of("b", "a", "b"),
                FormToolPolicy.intersectAllowedTools("skill_on_demand", snapshot),
                "mode 必须精确匹配 SKILL_ON_DEMAND");
    }

    @Test
    void legacyModeIgnoresDeniedTools() {
        Map<String, Object> snapshot = snapshotWithAllowedAndDenied(
                List.of("searchWeb", "readFile"), List.of("searchWeb"));
        assertEquals(List.of("searchWeb", "readFile"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_LEGACY_ALL_TOOLS, snapshot));
    }

    @Test
    void legacyModeReturnsNullWhenSnapshotOrAllowedKeyMissing() {
        assertNull(FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_LEGACY_ALL_TOOLS, null));
        assertNull(FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_LEGACY_ALL_TOOLS, Map.of()));
        assertNull(FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_LEGACY_ALL_TOOLS,
                Map.of("denied_tools", List.of("readFile"))));
    }

    @Test
    void legacyModeReturnsEmptyListForNullOrNonCollectionAllowedValue() {
        assertEquals(List.of(), FormToolPolicy.intersectAllowedTools(
                FormArchitecture.MODE_LEGACY_ALL_TOOLS, snapshotWithAllowed(null)));
        assertEquals(List.of(), FormToolPolicy.intersectAllowedTools(
                FormArchitecture.MODE_LEGACY_ALL_TOOLS, snapshotWithAllowed("readFile")));
    }

    @Test
    void snapshotAllowedToolsSkipsNullBlankEntriesAndKeepsOrderAndDuplicates() {
        Map<String, Object> snapshot = snapshotWithAllowed(
                Arrays.asList("a", null, "  ", "b", 5, "a"));
        assertEquals(List.of("a", "b", "5", "a"), FormToolPolicy.snapshotAllowedTools(snapshot));
        assertNull(FormToolPolicy.snapshotAllowedTools(Map.of()));
        assertNull(FormToolPolicy.snapshotAllowedTools(null));
    }

    @Test
    void skillModeWithNullSnapshotKeepsOnlyExclusiveTools() {
        assertEquals(EXPECTED_EXCLUSIVE_TOOLS,
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, null));
    }

    @Test
    void skillModeWithoutAllowedKeyKeepsOnlyExclusiveTools() {
        assertEquals(EXPECTED_EXCLUSIVE_TOOLS, FormToolPolicy.intersectAllowedTools(
                FormArchitecture.MODE_SKILL_ON_DEMAND, Map.of()));
        assertEquals(EXPECTED_EXCLUSIVE_TOOLS, FormToolPolicy.intersectAllowedTools(
                FormArchitecture.MODE_SKILL_ON_DEMAND, snapshotWithAllowed(null)));
        assertEquals(EXPECTED_EXCLUSIVE_TOOLS, FormToolPolicy.intersectAllowedTools(
                FormArchitecture.MODE_SKILL_ON_DEMAND, snapshotWithAllowed(List.of())));
    }

    @Test
    void skillModeAddsBaseToolsOnlyWhenPresentInSnapshotAllowedTools() {
        assertEquals(List.of("executePython", "listFiles", "readFile", "writeFile",
                        "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND,
                        snapshotWithAllowed(List.of("executePython"))));
        assertEquals(List.of("searchWeb", "listFiles", "readFile", "writeFile",
                        "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND,
                        snapshotWithAllowed(List.of("searchWeb", "queryMarketDb"))));
        assertEquals(EXPECTED_WHITELIST,
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND,
                        snapshotWithAllowed(List.of("executePython", "searchWeb", "getStockInfo", "readFile"))));
        assertEquals(EXPECTED_EXCLUSIVE_TOOLS,
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND,
                        snapshotWithAllowed(List.of("getStockInfo", "ragSearch"))));
    }

    @Test
    void skillModeRemovesDeniedToolsFromBothBaseAndFileTools() {
        Map<String, Object> denyBaseAndFile = snapshotWithAllowedAndDenied(
                List.of("executePython", "searchWeb"),
                List.of("searchWeb", "readFile"));
        assertEquals(List.of("executePython", "listFiles", "writeFile", "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, denyBaseAndFile));

        Map<String, Object> denyBase = snapshotWithAllowedAndDenied(
                List.of("executePython", "searchWeb"), List.of("executePython"));
        assertEquals(List.of("searchWeb", "listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, denyBase));
    }

    @Test
    void skillModeIgnoresDeniedToolsOfOtherTypeOrNonWhitelistMembers() {
        Map<String, Object> otherToolsDenied = snapshotWithAllowedAndDenied(
                List.of("executePython", "searchWeb"), List.of("getStockInfo", "ragSearch"));
        assertEquals(EXPECTED_WHITELIST,
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, otherToolsDenied));

        Map<String, Object> nonCollectionDenied = snapshotWithAllowedAndDenied(
                List.of("executePython", "searchWeb"), "readFile");
        assertEquals(EXPECTED_WHITELIST,
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, nonCollectionDenied));

        Map<String, Object> nullDenied = snapshotWithAllowedAndDenied(
                List.of("executePython", "searchWeb"), null);
        assertEquals(EXPECTED_WHITELIST,
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, nullDenied));
    }

    @Test
    void skillModeRemovesDeniedFileToolsEvenWithoutBaseToolPermissions() {
        Map<String, Object> snapshot = snapshotWithAllowedAndDenied(
                List.of(), List.of("listFiles", "grepFiles"));
        assertEquals(List.of("readFile", "writeFile", "editFile", "deleteFile", "queryBusinessData"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, snapshot));
    }

    @Test
    void skillModeRemovesDeniedQueryBusinessData() {
        Map<String, Object> snapshot = snapshotWithAllowedAndDenied(
                List.of("executePython", "searchWeb"), List.of("queryBusinessData"));
        assertEquals(List.of("executePython", "searchWeb", "listFiles", "readFile", "writeFile",
                        "editFile", "deleteFile", "grepFiles"),
                FormToolPolicy.intersectAllowedTools(FormArchitecture.MODE_SKILL_ON_DEMAND, snapshot));
    }

    private static Map<String, Object> snapshotWithAllowed(Object allowed) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("allowed_tools", allowed);
        return snapshot;
    }

    private static Map<String, Object> snapshotWithAllowedAndDenied(Object allowed, Object denied) {
        Map<String, Object> snapshot = snapshotWithAllowed(allowed);
        snapshot.put("denied_tools", denied);
        return snapshot;
    }
}
