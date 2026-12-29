package world.willfrog.agent.tools.business;

import dev.langchain4j.agent.tool.Tool;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.search.SearchTools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 通过反射核对统一入口 26 个能力声明的参数名与原 {@code @Tool} 方法形参名一致，
 * 防止入口参数表与旧工具实现漂移。
 */
class BusinessDataEntryReflectionContractTest {

    private static final Map<String, Class<?>> TOOL_CLASSES = toolClasses();

    @Test
    void declaredParamNamesMatchOriginalToolMethodParameters() {
        assertEquals(26, BusinessDataCapability.values().length);
        for (BusinessDataCapability capability : BusinessDataCapability.values()) {
            Class<?> toolClass = TOOL_CLASSES.get(capability.originalTool());
            assertNotNull(toolClass, "未登记原工具类: " + capability.originalTool());
            Method toolMethod = findToolMethod(toolClass, capability.originalTool());
            assertNotNull(toolMethod,
                    "找不到 @Tool 方法 " + capability.originalTool() + " 在 " + toolClass.getSimpleName());
            List<String> actualNames = new ArrayList<>();
            for (Parameter parameter : toolMethod.getParameters()) {
                actualNames.add(parameter.getName());
            }
            assertEquals(actualNames, capability.paramNames(),
                    "能力 " + capability.capability() + " 与原工具 "
                            + capability.originalTool() + " 参数名不一致");
            assertTrue(toolMethod.isAnnotationPresent(Tool.class));
        }
    }

    @Test
    void allCapabilityNamesAndOriginalToolsAreUnique() {
        Map<String, String> capabilityToTool = new LinkedHashMap<>();
        for (BusinessDataCapability capability : BusinessDataCapability.values()) {
            assertTrue(capabilityToTool.put(capability.capability(), capability.originalTool()) == null,
                    "能力名重复: " + capability.capability());
        }
        assertEquals(26, capabilityToTool.size());
        assertEquals(26, capabilityToTool.values().stream().distinct().count());
    }

    private static Method findToolMethod(Class<?> toolClass, String methodName) {
        for (Method method : toolClass.getDeclaredMethods()) {
            if (method.getName().equals(methodName) && method.isAnnotationPresent(Tool.class)) {
                return method;
            }
        }
        return null;
    }

    private static Map<String, Class<?>> toolClasses() {
        Map<String, Class<?>> map = new LinkedHashMap<>();
        for (String name : List.of("getStockInfo", "getStockDaily", "getStockSwIndustryInfo",
                "searchStock", "searchIndex", "getIndexInfo", "getIndexDaily", "searchAssetInfo",
                "getTradingDaysSummary", "isTradingDay", "searchFund", "getExchangeAssetDaily",
                "getOffExchangeAssetDaily", "getEtfAdj", "getListedAssetShareSize",
                "getSpecialAssetDaily", "getFinancialReport")) {
            map.put(name, MarketDataTools.class);
        }
        map.put("queryMarketDb", MarketDbQueryTools.class);
        map.put("ragSearch", RagTools.class);
        map.put("loadDocument", RagTools.class);
        map.put("getUsMarketNews", SearchTools.class);
        map.put("resolveFinanceMethods", FinanceMethodTools.class);
        map.put("loadToolGuide", LoadToolGuideTool.class);
        map.put("listMyData", ListMyDataTool.class);
        map.put("queryDataset", DatasetQueryTools.class);
        map.put("promoteDatasetToPlatform", PromoteDatasetTool.class);
        return map;
    }
}
