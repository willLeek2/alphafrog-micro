package world.willfrog.agent.tools.finance;

import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.finance.FinanceMethodResolutionSink;
import world.willfrog.agent.platform.finance.FinanceMethodResolverClient;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 金融方法建议工具：把自然语言问题映射为目录内的候选方法，并返回待澄清项。
 *
 * <p>本工具是只读建议工具，不执行计算，不受代码解释器开关限制。
 * 查询在内存中对照仓库已提交 yaml 的别名与常用说法完成匹配，不调用远程模型，也不写入快照。</p>
 */
@Component
@Slf4j
public class FinanceMethodTools {

    private static final int MAX_QUERY_BYTES = 4096;
    private static final int MAX_CONTEXT_BYTES = 4096;

    private final FinanceMethodSpecCatalog specCatalog;
    private final FinanceMethodSuggestionRenderer renderer;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    @SuppressWarnings("unused")
    private FinanceMethodResolverClient resolverClient;

    @Autowired(required = false)
    @SuppressWarnings("unused")
    private FinanceMethodResolutionSink resolutionSink;

    @Autowired(required = false)
    private FinanceTargetEnvironmentProvider targetEnvironmentProvider;

    public FinanceMethodTools(FinanceMethodSpecCatalog specCatalog,
                              FinanceMethodSuggestionRenderer renderer,
                              ObjectMapper objectMapper) {
        this.specCatalog = specCatalog;
        this.renderer = renderer;
        this.objectMapper = objectMapper;
    }

    // Package-private setters for unit tests that assert these collaborators are unused.
    void setResolverClient(FinanceMethodResolverClient resolverClient) {
        this.resolverClient = resolverClient;
    }

    void setResolutionSink(FinanceMethodResolutionSink resolutionSink) {
        this.resolutionSink = resolutionSink;
    }

    void setTargetEnvironmentProvider(FinanceTargetEnvironmentProvider targetEnvironmentProvider) {
        this.targetEnvironmentProvider = targetEnvironmentProvider;
    }

    @Tool
    public String resolveFinanceMethods(
            @P(value = "用户自然语言问题，必填", required = true) String query,
            @P(value = "可选自然语言上下文") String context) {
        return resolveFinanceMethodsPrompt(query, context).text();
    }

    public PromptText resolveFinanceMethodsPrompt(String query, String context) {
        try {
            return resolveFinanceMethodsInternal(query, context);
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            log.error("resolveFinanceMethods failed", e);
            return fail("TOOL_ERROR", "Failed to resolve finance methods: " + nvl(e.getMessage()));
        }
    }

    private PromptText resolveFinanceMethodsInternal(String query, String context) {
        if (query == null || query.isBlank()) {
            return fail("INVALID_INPUT", "query is required");
        }
        if (query.getBytes(StandardCharsets.UTF_8).length > MAX_QUERY_BYTES
                || (context != null && context.getBytes(StandardCharsets.UTF_8).length > MAX_CONTEXT_BYTES)) {
            return fail("INPUT_TOO_LARGE", "query or context exceeds byte limit");
        }

        List<FinanceMethodSpec> matches = matchInMemory(query, context);
        FinanceMethodSuggestionRenderer.TargetEnvironment targetEnv = readTargetEnvironment();

        if (matches.size() == 1) {
            FinanceMethodSpec spec = matches.get(0);
            Map<String, Object> suggestion = renderer.render(
                    spec.getMethodId(),
                    spec.getVersion(),
                    spec.getSpecDigest(),
                    "内存匹配：别名精确相等或常用说法包含匹配",
                    List.of(),
                    List.of(),
                    targetEnv);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "MATCHED");
            data.put("suggestions", List.of(suggestion));
            return ok(data);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", matches.isEmpty() ? "NO_MATCH" : "AMBIGUOUS");
        data.put("suggestions", List.of());
        data.put("clarificationQuestions", clarificationFor(matches));
        return ok(data);
    }

    private List<FinanceMethodSpec> matchInMemory(String query, String context) {
        String normalizedQuery = normalize(query);
        String phraseHaystack = context == null || context.isBlank()
                ? normalizedQuery
                : normalize(query + " " + context);
        List<FinanceMethodSpec> hits = new ArrayList<>();
        for (FinanceMethodSpec spec : specCatalog.listAll()) {
            if (matchesSpec(spec, normalizedQuery, phraseHaystack)) {
                hits.add(spec);
            }
        }
        return hits;
    }

    private boolean matchesSpec(FinanceMethodSpec spec, String normalizedQuery, String phraseHaystack) {
        FinanceMethodSpec.FinanceResolverHints hints = spec.getResolverHints();
        if (hints == null) {
            return false;
        }
        List<String> aliases = hints.getAliases() == null ? List.of() : hints.getAliases();
        for (String alias : aliases) {
            if (alias != null && !alias.isBlank() && normalizedQuery.equals(normalize(alias))) {
                return true;
            }
        }
        List<String> phrases = hints.getCommonPhrases() == null ? List.of() : hints.getCommonPhrases();
        for (String phrase : phrases) {
            if (phrase == null || phrase.isBlank()) {
                continue;
            }
            String normalizedPhrase = normalize(phrase);
            if (!normalizedPhrase.isEmpty() && phraseHaystack.contains(normalizedPhrase)) {
                return true;
            }
        }
        return false;
    }

    private List<String> clarificationFor(List<FinanceMethodSpec> matches) {
        if (matches.isEmpty()) {
            return List.of("没有匹配到金融公式，请改用指标的常用名称或更完整的说法。");
        }
        String names = matches.stream()
                .map(FinanceMethodSpec::getDisplayName)
                .collect(Collectors.joining("、"));
        return List.of("匹配到多个公式（" + names + "），请改用更具体的名称。");
    }

    private String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.trim().toLowerCase().replace('　', ' ');
    }

    private FinanceMethodSuggestionRenderer.TargetEnvironment readTargetEnvironment() {
        if (targetEnvironmentProvider == null) {
            return null;
        }
        return targetEnvironmentProvider.currentTargetEnvironment().orElse(null);
    }

    private PromptText ok(Map<String, Object> data) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("tool", "resolveFinanceMethods");
        payload.put("data", data == null ? Map.of() : data);
        payload.put("error", null);
        return writeJson(payload);
    }

    private PromptText fail(String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("tool", "resolveFinanceMethods");
        payload.put("data", Map.of());
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", nvl(code));
        err.put("message", message == null ? "" : message);
        err.put("details", Map.of());
        ToolFailureCategory.putCategoryIfResolved(err, code, null);
        payload.put("error", err);
        return writeJson(payload);
    }

    private PromptText writeJson(Object payload) {
        try {
            return ProducerPromptTexts.json(objectMapper, payload);
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            return PromptText.runtimeData("{\"ok\":false,\"tool\":\"resolveFinanceMethods\",\"error\":{\"code\":\"JSON_SERIALIZE_ERROR\",\"message\":\""
                    + escapeJson(nvl(e.getMessage())) + "\"}}");
        }
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }

    private String escapeJson(String text) {
        return nvl(text).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
