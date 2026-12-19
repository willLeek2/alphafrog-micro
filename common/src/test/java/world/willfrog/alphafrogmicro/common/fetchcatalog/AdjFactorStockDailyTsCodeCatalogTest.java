package world.willfrog.alphafrogmicro.common.fetchcatalog;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdjFactorStockDailyTsCodeCatalogTest {

    private static FetchCatalogConfigLoader loader;

    @BeforeAll
    static void loadCatalog() {
        loader = new FetchCatalogConfigLoader();
        loader.load();
    }

    @Test
    void adjFactorLeafAndTaskSetDeclareOptionalTsCode() {
        FetchDataTypeConfig config = loader.findConfig("adj_factor");
        assertNotNull(config);
        assertOptionalTsCode(config.findTaskVariant(1));
        assertOptionalTsCode(config.findTaskSetVariant(1));
    }

    @Test
    void stockDailyLeafAndTradeDateTaskSetDeclareOptionalTsCode() {
        FetchDataTypeConfig config = loader.findConfig("stock_daily");
        assertNotNull(config);
        assertOptionalTsCode(config.findTaskVariant(1));
        assertOptionalTsCode(config.findTaskVariant(3));
        assertOptionalTsCode(config.findTaskSetVariant(1));
    }

    private static void assertOptionalTsCode(TaskVariantConfig variant) {
        assertNotNull(variant);
        assertContainsOptionalTsCode(variant.getRequiredParams(), variant.getOptionalParams(), variant.getParamDefs());
    }

    private static void assertOptionalTsCode(TaskSetVariantConfig variant) {
        assertNotNull(variant);
        assertContainsOptionalTsCode(variant.getRequiredParams(), variant.getOptionalParams(), variant.getParamDefs());
    }

    private static void assertContainsOptionalTsCode(
            List<String> requiredParams,
            List<String> optionalParams,
            Map<String, ParamDef> paramDefs
    ) {
        assertNotNull(optionalParams);
        assertTrue(optionalParams.contains("ts_code"));
        if (requiredParams != null) {
            assertFalse(requiredParams.contains("ts_code"));
        }
        assertNotNull(paramDefs);
        ParamDef def = paramDefs.get("ts_code");
        assertNotNull(def);
        assertEquals("string", def.getType());
        assertEquals("证券代码", def.getLabel());
        assertNotNull(def.getDescription());
        assertFalse(def.getDescription().isBlank());
    }
}
