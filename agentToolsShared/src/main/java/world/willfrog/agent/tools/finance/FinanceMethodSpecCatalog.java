package world.willfrog.agent.tools.finance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 加载 classpath 中已提交的 18 份 MethodSpec yaml，启动时计算摘要并建立索引。
 *
 * <p>匹配目录直接读仓库内 yaml，不再依赖编译插件生成的 JSON。</p>
 */
@Component
@Slf4j
public class FinanceMethodSpecCatalog {

    private static final String SPEC_PREFIX = "finance/method-specs/v1/";
    private static final String[] SPEC_FILES = {
            "cagr.yaml",
            "annualized_volatility.yaml",
            "sharpe_ratio.yaml",
            "rolling_pe.yaml",
            "price_to_book.yaml",
            "index_pe_pb.yaml",
            "dividend_yield.yaml",
            "free_float_turnover.yaml",
            "dupont_roe.yaml",
            "forward_pe_peg.yaml",
            "price_momentum.yaml",
            "moving_average.yaml",
            "etf_adj_return.yaml",
            "fund_accum_nav_return.yaml",
            "cb_daily_return.yaml",
            "drawdown_sortino_calmar.yaml",
            "cb_premium.yaml",
            "ah_premium.yaml"
    };

    private final ObjectMapper objectMapper;
    private final Map<String, FinanceMethodSpec> specsByIdentity;

    public FinanceMethodSpecCatalog(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.specsByIdentity = loadCatalog();
    }

    /**
     * 按方法三元组（methodId + version + specDigest）查找规范。
     */
    public Optional<FinanceMethodSpec> find(String methodId, String version, String specDigest) {
        return Optional.ofNullable(specsByIdentity.get(identityKey(methodId, version, specDigest)));
    }

    /**
     * 按 methodId 查找任意版本（目录内通常只有一个）。
     */
    public Optional<FinanceMethodSpec> findByMethodId(String methodId) {
        return specsByIdentity.values().stream()
                .filter(s -> s.getMethodId().equals(methodId))
                .findFirst();
    }

    /**
     * 返回按 methodId 排序后的全部规范。
     */
    public List<FinanceMethodSpec> listAll() {
        return specsByIdentity.values().stream()
                .sorted(Comparator.comparing(FinanceMethodSpec::getMethodId))
                .collect(Collectors.toList());
    }

    @SuppressWarnings("unchecked")
    private Map<String, FinanceMethodSpec> loadCatalog() {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Map<String, FinanceMethodSpec> result = new LinkedHashMap<>();
        for (String fileName : SPEC_FILES) {
            String resourcePath = SPEC_PREFIX + fileName;
            String raw = readClasspath(resourcePath);
            if (raw == null || raw.isBlank()) {
                throw new IllegalStateException("Finance method-spec yaml missing: " + resourcePath);
            }
            Object loaded = yaml.load(raw);
            if (!(loaded instanceof Map<?, ?> rootRaw)) {
                throw new IllegalStateException("Finance method-spec yaml root must be a mapping: " + resourcePath);
            }
            Map<String, Object> root = (Map<String, Object>) rootRaw;
            String digest = computeDigestFromMap(root);
            FinanceMethodSpec spec = parseCanonical(root, digest);
            String key = identityKey(spec.getMethodId(), spec.getVersion(), spec.getSpecDigest());
            if (result.containsKey(key)) {
                throw new IllegalStateException("Duplicate finance method-spec identity: " + key);
            }
            result.put(key, spec);
        }
        return Collections.unmodifiableMap(result);
    }

    private String computeDigestFromMap(Map<String, Object> root) {
        try {
            Map<String, Object> copy = new LinkedHashMap<>(root);
            copy.remove("specDigest");
            Object sorted = objectMapper.convertValue(copy, TreeMap.class);
            ObjectMapper stableMapper = new ObjectMapper();
            stableMapper.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
            byte[] bytes = stableMapper.writeValueAsBytes(sorted);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            return "sha256:" + java.util.HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute specDigest", e);
        }
    }

    @SuppressWarnings("unchecked")
    private FinanceMethodSpec parseCanonical(Map<String, Object> root, String specDigest) {

        FinanceMethodSpec.FinanceMethodSpecBuilder builder = FinanceMethodSpec.builder()
                .schemaVersion(str(root.get("schemaVersion")))
                .methodId(str(root.get("methodId")))
                .version(str(root.get("version")))
                .displayName(str(root.get("displayName")))
                .definition(str(root.get("definition")))
                .specDigest(specDigest);

        Object hints = root.get("resolverHints");
        if (hints instanceof Map) {
            Map<String, Object> hm = (Map<String, Object>) hints;
            builder.resolverHints(FinanceMethodSpec.FinanceResolverHints.builder()
                    .aliases(listOfString(hm.get("aliases")))
                    .commonPhrases(listOfString(hm.get("commonPhrases")))
                    .clarificationDimensions(parseDimensions(hm.get("clarificationDimensions")))
                    .build());
        }

        Object params = root.get("parameters");
        if (params instanceof Map) {
            Map<String, Object> pm = (Map<String, Object>) params;
            Map<String, FinanceMethodSpec.FinanceParameter> parameterMap = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : pm.entrySet()) {
                String key = e.getKey();
                Object value = e.getValue();
                if (value instanceof Map) {
                    Map<String, Object> vd = (Map<String, Object>) value;
                    parameterMap.put(key, FinanceMethodSpec.FinanceParameter.builder()
                            .name(key)
                            .type(str(vd.get("type")))
                            .required(bool(vd.get("required")))
                            .defaultValue(vd.get("default"))
                            .minimum(vd.get("minimum"))
                            .maximum(vd.get("maximum"))
                            .enumValues(listOfObject(vd.get("enum")))
                            .meaning(str(vd.get("meaning")))
                            .description(str(vd.get("description")))
                            .build());
                }
            }
            builder.parameters(parameterMap);
        }

        Object conventions = root.get("conventions");
        if (conventions instanceof Map) {
            builder.conventions(deepStringObjectMap(conventions));
        }
        Object extensions = root.get("extensions");
        if (extensions instanceof Map) {
            builder.extensions(deepStringObjectMap(extensions));
        }

        Object outputs = root.get("outputs");
        if (outputs instanceof List) {
            builder.outputs(((List<Map<String, Object>>) outputs).stream()
                    .map(o -> FinanceMethodSpec.FinanceOutput.builder()
                            .name(str(o.get("name")))
                            .unit(str(o.get("unit")))
                            .description(str(o.get("description")))
                            .displayFormat(str(o.get("displayFormat")))
                            .build())
                    .collect(Collectors.toList()));
        }

        Object lib = root.get("libraryBinding");
        if (lib instanceof Map) {
            Map<String, Object> lm = (Map<String, Object>) lib;
            builder.libraryBinding(FinanceMethodSpec.FinanceLibraryBinding.builder()
                    .packageName(str(lm.get("package")))
                    .function(str(lm.get("function")))
                    .apiCompatRange(str(lm.get("apiCompatRange")))
                    .build());
        }

        builder.sourceRefs(listOfString(root.get("sourceRefs")));

        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> deepStringObjectMap(Object value) {
        Map<String, Object> map = (Map<String, Object>) value;
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getValue() instanceof Map) {
                result.put(e.getKey(), (Map<String, Object>) e.getValue());
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<FinanceMethodSpec.ClarificationDimension> parseDimensions(Object value) {
        if (!(value instanceof List)) {
            return Collections.emptyList();
        }
        return ((List<Map<String, Object>>) value).stream()
                .map(d -> FinanceMethodSpec.ClarificationDimension.builder()
                        .id(str(d.get("id")))
                        .question(str(d.get("question")))
                        .build())
                .collect(Collectors.toList());
    }

    @SuppressWarnings("unchecked")
    private List<String> listOfString(Object value) {
        if (!(value instanceof List)) {
            return Collections.emptyList();
        }
        return ((List<Object>) value).stream().map(String::valueOf).collect(Collectors.toList());
    }

    @SuppressWarnings("unchecked")
    private List<Object> listOfObject(Object value) {
        if (!(value instanceof List)) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList((List<Object>) value);
    }

    private String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private Boolean bool(Object value) {
        return value instanceof Boolean ? (Boolean) value : null;
    }

    private String readClasspath(String path) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = getClass().getClassLoader();
        }
        try (InputStream is = cl.getResourceAsStream(path)) {
            if (is == null) {
                return null;
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read classpath resource: " + path, e);
        }
    }

    private static String identityKey(String methodId, String version, String specDigest) {
        return methodId + "@" + version + "@" + specDigest;
    }
}
