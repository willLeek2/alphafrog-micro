package world.willfrog.agentlangchain.tools;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import world.willfrog.agent.platform.service.ToolDescriptionTexts;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.catalog.MarketDataAdvancedToolCatalog;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.registry.AgentToolRegistry.CapabilityGate;
import world.willfrog.agent.tools.search.SearchTools;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 构建 run 级工具目录。能力过滤统一取自 {@link AgentToolRegistry} 的门控元数据，
 * 保证运行时目录、对外 API 目录与注册表的单一真相源一致。
 * 写给模型的工具说明在拼装完成后覆盖成进程默认集合正文，反射只提供参数结构。
 */
final class ToolCatalogBuilder {

    private ToolCatalogBuilder() {
    }

    static List<ToolSpecification> buildSpecifications(MarketDataTools marketDataTools,
                                                       RagTools ragTools,
                                                       SearchTools searchTools,
                                                       PythonSandboxTools pythonSandboxTools,
                                                       DatasetQueryTools datasetQueryTools,
                                                       MarketDbQueryTools marketDbQueryTools,
                                                       ListMyDataTool listMyDataTool,
                                                       PromoteDatasetTool promoteDatasetTool,
                                                       LoadToolGuideTool loadToolGuideTool,
                                                       RereadToolHandler rereadToolHandler,
                                                       boolean webSearchEnabled,
                                                       boolean codeInterpreterEnabled,
                                                       boolean smartRetrievalEnabled,
                                                       SandboxFileTools sandboxFileTools,
                                                       boolean skillWorkspaceEnabled) {
        List<ToolSpecification> specifications = new ArrayList<>();
        addSpecsIfPresent(specifications, marketDataTools);
        addSpecsIfPresent(specifications, ragTools);
        addSpecsIfPresent(specifications, searchTools);
        addSpecsIfPresent(specifications, pythonSandboxTools);
        addSpecsIfPresent(specifications, datasetQueryTools);
        addSpecsIfPresent(specifications, marketDbQueryTools);
        addSpecsIfPresent(specifications, listMyDataTool);
        addSpecsIfPresent(specifications, promoteDatasetTool);
        addSpecsIfPresent(specifications, loadToolGuideTool);
        addSpecsIfPresent(specifications, rereadToolHandler);
        addSpecsIfPresent(specifications, sandboxFileTools);
        specifications.add(BusinessDataToolCatalog.specification());

        List<ToolSpecification> filtered = specifications.stream()
                .filter(spec -> isCapabilityEnabled(AgentToolRegistry.require(spec.name()).capabilityGate(),
                        webSearchEnabled, codeInterpreterEnabled, smartRetrievalEnabled, skillWorkspaceEnabled))
                .collect(Collectors.toCollection(ArrayList::new));

        List<ToolSpecification> merged = MarketDataAdvancedToolCatalog.mergeCanonical(filtered);
        List<ToolSpecification> result = addSubAgentControlToolsIfAbsent(
                addExportAndSnapshotToolsIfAbsent(addResolveFinanceMethodsIfAbsent(merged)));
        // 目录里的每个工具名都必须已在注册表登记，未登记就直接抛错，避免漏进未登记工具。
        result.forEach(spec -> AgentToolRegistry.require(spec.name()));
        return applyAuthorityDescriptions(result);
    }

    /**
     * 反射只负责参数结构；写给模型的说明一律覆盖成进程默认集合正文。
     * 默认集合尚未读取时失败，不再在 Java 里放备用副本。
     */
    private static List<ToolSpecification> applyAuthorityDescriptions(List<ToolSpecification> specifications) {
        List<ToolSpecification> result = new ArrayList<>(specifications.size());
        for (ToolSpecification spec : specifications) {
            result.add(spec.toBuilder().description(ToolDescriptionTexts.require(spec.name())).build());
        }
        return List.copyOf(result);
    }

    private static void addSpecsIfPresent(List<ToolSpecification> target, Object toolBean) {
        if (toolBean != null) {
            target.addAll(ToolSpecifications.toolSpecificationsFrom(toolBean));
        }
    }

    private static boolean isCapabilityEnabled(CapabilityGate gate,
                                               boolean webSearchEnabled,
                                               boolean codeInterpreterEnabled,
                                               boolean smartRetrievalEnabled,
                                               boolean skillWorkspaceEnabled) {
        return switch (gate) {
            case NONE -> true;
            case WEB_SEARCH -> webSearchEnabled;
            case CODE_INTERPRETER -> codeInterpreterEnabled;
            case SMART_RETRIEVAL -> smartRetrievalEnabled;
            case SKILL_WORKSPACE -> skillWorkspaceEnabled;
            case ADJ_FACTOR -> true;
        };
    }

    static ToolSpecification resolveFinanceMethodsSpecification() {
        return ToolSpecification.builder()
                .name("resolveFinanceMethods")
                .description(ToolDescriptionTexts.require("resolveFinanceMethods"))
                .parameters(JsonObjectSchema.builder()
                        .addProperty("query", JsonStringSchema.builder()
                                .description("The user's raw natural-language financial question (required).")
                                .build())
                        .addProperty("context", JsonStringSchema.builder()
                                .description("Optional natural-language context, e.g. already-fetched data or missing boundary hints.")
                                .build())
                        .required(List.of("query"))
                        .build())
                .build();
    }

    public static List<ToolSpecification> addResolveFinanceMethodsIfAbsent(List<ToolSpecification> specifications) {
        boolean exists = specifications.stream().anyMatch(spec -> "resolveFinanceMethods".equals(spec.name()));
        if (exists) {
            return specifications;
        }
        List<ToolSpecification> result = new ArrayList<>(specifications);
        result.add(resolveFinanceMethodsSpecification());
        return result;
    }

    static List<ToolSpecification> addExportAndSnapshotToolsIfAbsent(List<ToolSpecification> specifications) {
        List<ToolSpecification> result = new ArrayList<>(specifications);
        if (result.stream().noneMatch(spec -> "exportMarketHistory".equals(spec.name()))) {
            result.add(ToolSpecification.builder()
                    .name("exportMarketHistory")
                    .description(ToolDescriptionTexts.require("exportMarketHistory"))
                    .parameters(exportMarketHistoryParameters())
                    .build());
        }
        if (result.stream().noneMatch(spec -> "getPortfolioSiloSnapshot".equals(spec.name()))) {
            result.add(ToolSpecification.builder()
                    .name("getPortfolioSiloSnapshot")
                    .description(ToolDescriptionTexts.require("getPortfolioSiloSnapshot"))
                    .parameters(getPortfolioSiloSnapshotParameters())
                    .build());
        }
        return result;
    }

    static JsonObjectSchema exportMarketHistoryParameters() {
        return JsonObjectSchema.builder()
                .addProperty("start_year", JsonIntegerSchema.builder()
                        .description("Inclusive start year. Integer, minimum 2017.")
                        .build())
                .addProperty("end_year", JsonIntegerSchema.builder()
                        .description("Inclusive end year. Span at most 10 years, not after the current Shanghai year.")
                        .build())
                .addProperty("kinds", JsonStringSchema.builder()
                        .description("Optional comma-separated kinds. Omit to export every registered kind.")
                        .build())
                .addProperty("include_delisted", JsonBooleanSchema.builder()
                        .description("Whether stock_list keeps delisted names. Default true.")
                        .build())
                .required(List.of("start_year", "end_year"))
                .additionalProperties(false)
                .build();
    }

    static JsonObjectSchema getPortfolioSiloSnapshotParameters() {
        return JsonObjectSchema.builder()
                .addProperty("portfolioId", JsonStringSchema.builder()
                        .description("Portfolio id as a decimal integer string.")
                        .build())
                .addProperty("silo", JsonStringSchema.builder()
                        .description("Optional silo name such as MANUAL or DISCIPLINE. Omit when the portfolio has exactly one silo.")
                        .build())
                .addProperty("as_of_date", JsonStringSchema.builder()
                        .description("Optional valuation date YYYYMMDD or YYYY-MM-DD. Alias of date.")
                        .build())
                .addProperty("date", JsonStringSchema.builder()
                        .description("Optional valuation date YYYYMMDD or YYYY-MM-DD. Alias of as_of_date.")
                        .build())
                .required(List.of("portfolioId"))
                .additionalProperties(false)
                .build();
    }

    static List<ToolSpecification> addSubAgentControlToolsIfAbsent(List<ToolSpecification> specifications) {
        List<ToolSpecification> result = new ArrayList<>(specifications);
        if (result.stream().noneMatch(spec -> "spawnSubAgent".equals(spec.name()))) {
            result.add(ToolSpecification.builder()
                    .name("spawnSubAgent")
                    .description(ToolDescriptionTexts.require("spawnSubAgent"))
                    .parameters(JsonObjectSchema.builder()
                            .addProperty("goal", JsonStringSchema.builder()
                                    .description("Concrete child-agent goal. Required and non-blank.")
                                    .build())
                            .addProperty("context", JsonStringSchema.builder()
                                    .description("Optional bounded context that helps complete the goal.")
                                    .build())
                            .required(List.of("goal"))
                            .additionalProperties(false)
                            .build())
                    .build());
        }
        if (result.stream().noneMatch(spec -> "waitForSubAgent".equals(spec.name()))) {
            result.add(ToolSpecification.builder()
                    .name("waitForSubAgent")
                    .description(ToolDescriptionTexts.require("waitForSubAgent"))
                    .parameters(JsonObjectSchema.builder()
                            .addProperty("subAgentIds", JsonArraySchema.builder()
                                    .description("One or more ids returned by spawnSubAgent.")
                                    .items(JsonStringSchema.builder().build())
                                    .build())
                            .addProperty("timeoutMillis", JsonIntegerSchema.builder()
                                    .description("Optional wait duration in milliseconds; the server applies a bounded maximum.")
                                    .build())
                            .required(List.of("subAgentIds"))
                            .additionalProperties(false)
                            .build())
                    .build());
        }
        return result;
    }
}
