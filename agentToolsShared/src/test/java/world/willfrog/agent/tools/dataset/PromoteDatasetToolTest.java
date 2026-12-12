package world.willfrog.agent.tools.dataset;

import dev.langchain4j.agent.tool.P;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromoteDatasetToolTest {

    @Test
    void toolDeclarationHasThreeRequiredParameters() throws Exception {
        Method method = PromoteDatasetTool.class.getMethod(
                "promoteDatasetToPlatform", String.class, String.class, String.class);
        List<String> required = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            P annotation = parameter.getAnnotation(P.class);
            if (annotation != null && annotation.required()) {
                required.add(annotation.value());
            }
        }
        assertEquals(3, required.size());
        assertTrue(required.get(0).contains("表格标识") || required.get(0).contains("dataset_id"));
        assertTrue(required.get(1).contains("名称"));
        assertTrue(required.get(2).contains("描述") || required.get(2).contains("说明"));
    }

    @Test
    void inClassHintsDoNotTellModelToCallListMyData() {
        assertFalse(PromoteDatasetTool.MISSING_TABLE_ID_HINT.toLowerCase().contains("listmydata"));
        assertFalse(PromoteDatasetTool.LOOKUP_FAILED_HINT.toLowerCase().contains("listmydata"));
        assertFalse(PromoteDatasetTool.ALREADY_PLATFORM_OBJECT_HINT.toLowerCase().contains("listmydata"));
        assertFalse(PromoteDatasetTool.LOOKUP_FAILED_HINT.contains("先调用"));
        assertTrue(PromoteDatasetTool.LOOKUP_FAILED_HINT.contains("table id")
                || PromoteDatasetTool.LOOKUP_FAILED_HINT.contains("dataset"));
    }
}
