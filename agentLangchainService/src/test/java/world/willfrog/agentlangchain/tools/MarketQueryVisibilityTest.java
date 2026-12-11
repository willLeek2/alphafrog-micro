package world.willfrog.agentlangchain.tools;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.PromptAuthorityTestingExtension;
import world.willfrog.agent.platform.service.ToolDescriptionTexts;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(PromptAuthorityTestingExtension.class)
class MarketQueryVisibilityTest {

    @AfterEach
    void clearContext() {
        AgentContext.clear();
    }

    @Test
    void adminDescriptionKeepsMarketStepsAndOmitsRejectionWording() {
        String description = ToolDescriptionTexts.require("queryMarketDb");
        assertTrue(description.contains("information_schema.tables"));
        assertTrue(description.contains("information_schema.columns"));
        assertTrue(description.contains("CTE"));
        assertFalse(description.contains("没有该标记时"));
        assertFalse(description.contains("普通用户看到的是同一份说明"));
    }

    @Test
    void queryDatasetDescriptionIsVisibleToOrdinaryUsers() {
        String description = ToolDescriptionTexts.require("queryDataset");
        assertFalse(description.isBlank());
        assertTrue(description.contains("数据集"));
    }

    @Test
    void hiddenRunDropsQueryMarketDbKeepsQueryDatasetAndRewritesStockSearch() {
        AgentContext.setMarketQueryVisible(false);
        List<ToolSpecification> visible = MarketQueryVisibility.apply(List.of(
                ToolSpecification.builder().name("queryMarketDb").description("原说明").build(),
                ToolSpecification.builder().name("queryDataset").description("数据集说明").build(),
                ToolSpecification.builder().name("searchStock").description("原说明").build(),
                ToolSpecification.builder().name("executePython").description("保持").build()));

        assertTrue(visible.stream().noneMatch(spec -> "queryMarketDb".equals(spec.name())));
        assertTrue(visible.stream().anyMatch(spec -> "queryDataset".equals(spec.name())));
        assertTrue(visible.stream().anyMatch(spec -> "executePython".equals(spec.name())));
        String stock = visible.stream()
                .filter(spec -> "searchStock".equals(spec.name()))
                .findFirst()
                .orElseThrow()
                .description();
        assertEquals("原说明", stock);
        assertTrue(visible.stream()
                .filter(spec -> "executePython".equals(spec.name()))
                .findFirst()
                .orElseThrow()
                .description()
                .equals("保持"));
    }

    @Test
    void unsetRunHidesQueryMarketDbAndAdminRunKeepsIt() {
        List<ToolSpecification> original = List.of(
                ToolSpecification.builder().name("queryMarketDb").description("原说明").build(),
                ToolSpecification.builder().name("queryDataset").description("数据集说明").build());
        assertFalse(AgentContext.getMarketQueryVisible());
        assertTrue(AgentContext.isMarketQueryHidden());
        List<ToolSpecification> hidden = MarketQueryVisibility.apply(original);
        assertTrue(hidden.stream().noneMatch(spec -> "queryMarketDb".equals(spec.name())));
        assertTrue(hidden.stream().anyMatch(spec -> "queryDataset".equals(spec.name())));
        AgentContext.setMarketQueryVisible(true);
        List<ToolSpecification> admin = MarketQueryVisibility.apply(original);
        assertTrue(admin.stream().anyMatch(spec -> "queryMarketDb".equals(spec.name())));
        assertTrue(admin.stream().anyMatch(spec -> "queryDataset".equals(spec.name())));
        AgentContext.clear();
        assertFalse(AgentContext.getMarketQueryVisible());
    }
}
