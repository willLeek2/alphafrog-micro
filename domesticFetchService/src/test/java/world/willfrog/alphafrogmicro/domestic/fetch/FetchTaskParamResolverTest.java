package world.willfrog.alphafrogmicro.domestic.fetch;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.fetchcatalog.FetchCatalogConfigLoader;
import world.willfrog.alphafrogmicro.common.fetchcatalog.ParamDef;
import world.willfrog.alphafrogmicro.common.fetchcatalog.TaskVariantConfig;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchErrorCategory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FetchTaskParamResolverTest {

    private FetchTaskParamResolver resolver() {
        FetchCatalogConfigLoader loader = mock(FetchCatalogConfigLoader.class);
        TaskVariantConfig variant = new TaskVariantConfig();
        variant.setSubType(1);
        variant.setRequiredParams(List.of("start_date"));
        Map<String, ParamDef> defs = new LinkedHashMap<>();

        ParamDef start = new ParamDef();
        start.setType("string");
        defs.put("start_date", start);

        ParamDef limit = new ParamDef();
        limit.setType("number");
        limit.setMin(1.0);
        limit.setMax(10.0);
        defs.put("limit", limit);

        ParamDef mode = new ParamDef();
        mode.setType("string");
        mode.setChoices(List.of("A", "B"));
        defs.put("mode", mode);

        ParamDef fixed = new ParamDef();
        fixed.setType("string");
        fixed.setFixed(true);
        fixed.setFixedValue("fixed-value");
        defs.put("fixed_param", fixed);

        ParamDef conflictA = new ParamDef();
        conflictA.setType("string");
        conflictA.setConflictsWith(List.of("conflict_b"));
        defs.put("conflict_a", conflictA);
        ParamDef conflictB = new ParamDef();
        conflictB.setType("string");
        defs.put("conflict_b", conflictB);

        ParamDef depA = new ParamDef();
        depA.setType("string");
        depA.setDependsOn(List.of("conflict_b"));
        defs.put("dep_param", depA);

        variant.setParamDefs(defs);
        when(loader.findTaskVariant("demo", 1)).thenReturn(variant);
        when(loader.resolveParamNames(eq("demo"), anyCollection())).thenAnswer(inv -> {
            Collection<String> names = inv.getArgument(1);
            return new ArrayList<>(names);
        });
        return new FetchTaskParamResolver(loader);
    }

    @Test
    void usesResolvedParamsSnapshotAndFlattensDottedKeys() {
        FetchTaskParamResolver resolver = resolver();
        Map<String, Object> taskParams = new LinkedHashMap<>();
        taskParams.put("start_date", "old");
        taskParams.put("extra", "keep");
        Map<String, Object> resolved = new LinkedHashMap<>();
        resolved.put("start_date", "20240101");
        resolved.put("trade_dates.end_date", "20240131");

        Map<String, Object> p = resolver.resolveForExecution("demo", 1, taskParams, resolved);
        assertEquals("20240101", p.get("start_date"));
        assertEquals("keep", p.get("extra"));
        assertEquals("20240131", p.get("end_date"));
    }

    @Test
    void missingRequiredParamIsRejectedWithCategory() {
        FetchTaskParamResolver resolver = resolver();
        FetchTaskValidationException e = assertThrows(FetchTaskValidationException.class,
                () -> resolver.resolveForExecution("demo", 1, Map.of(), null));
        assertEquals(FetchErrorCategory.MISSING_REQUIRED_PARAM, e.getCategory());
        assertEquals("start_date", e.getParamName());
    }

    @Test
    void numericRangeChoicesFixedConflictsAndDependsAreValidated() {
        FetchTaskParamResolver resolver = resolver();
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("start_date", "20240101");
        ok.put("limit", "5");
        ok.put("mode", "A");
        Map<String, Object> p = resolver.resolveForExecution("demo", 1, ok, null);
        assertEquals("fixed-value", p.get("fixed_param"));
        assertEquals(5, p.get("limit"));

        Map<String, Object> badRange = new LinkedHashMap<>(ok);
        badRange.put("limit", 99);
        FetchTaskValidationException range = assertThrows(FetchTaskValidationException.class,
                () -> resolver.resolveForExecution("demo", 1, badRange, null));
        assertEquals(FetchErrorCategory.INVALID_PARAM, range.getCategory());

        Map<String, Object> badType = new LinkedHashMap<>(ok);
        badType.put("limit", "abc");
        assertEquals(FetchErrorCategory.INVALID_PARAM,
                assertThrows(FetchTaskValidationException.class,
                        () -> resolver.resolveForExecution("demo", 1, badType, null)).getCategory());

        Map<String, Object> badChoice = new LinkedHashMap<>(ok);
        badChoice.put("mode", "C");
        assertEquals(FetchErrorCategory.INVALID_PARAM,
                assertThrows(FetchTaskValidationException.class,
                        () -> resolver.resolveForExecution("demo", 1, badChoice, null)).getCategory());

        Map<String, Object> conflict = new LinkedHashMap<>(ok);
        conflict.put("conflict_a", "1");
        conflict.put("conflict_b", "2");
        assertEquals(FetchErrorCategory.INVALID_PARAM,
                assertThrows(FetchTaskValidationException.class,
                        () -> resolver.resolveForExecution("demo", 1, conflict, null)).getCategory());

        Map<String, Object> missingDep = new LinkedHashMap<>();
        missingDep.put("start_date", "20240101");
        missingDep.put("dep_param", "x");
        assertEquals(FetchErrorCategory.INVALID_PARAM,
                assertThrows(FetchTaskValidationException.class,
                        () -> resolver.resolveForExecution("demo", 1, missingDep, null)).getCategory());
    }
}
