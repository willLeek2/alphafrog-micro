package world.willfrog.agent.tools.dataset;

import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * run 级局部编号的拆分与解析归集：executePython 与 queryDataset 共用同一份语义。
 *
 * <p>编号语义：模型传入的是当前 Run 内由 listMyData 分配的整数编号（dataset 与 manifest
 * 两套独立编号空间），不是持久化层的原始 ID，也不是磁盘路径。拆分兼容逗号分隔纯数字串
 * 与 JSON 数组字符串两种形态；解析把编号映射为 {@link AgentRunDatasetEntry}，无法解析的
 * token 记入 illegal 列表供调用方回填错误提示。</p>
 *
 * <p>{@link #resolveFlexibleIds} 在现有整数解析之上增加两类本地识别：本轮已经登记的原始
 * {@code dataset_id} 按 originalId 取条目；尚未挂载的 {@code ds_} 前缀写入未挂载列表，
 * 交给调用方去挂载。解析器只做本地反查，不发远程请求。</p>
 */
public final class RunLevelIdResolver {

    /** 平台数据对象标识前缀：尚未挂载的此类 token 写入未挂载列表。 */
    public static final String PLATFORM_OBJECT_ID_PREFIX = "ds_";

    private RunLevelIdResolver() {
    }

    /**
     * 把调用方传入的编号字符串拆成 token 数组。
     * 兼容逗号分隔的纯数字串与 JSON 数组字符串（含可选的双引号包裹）。
     * 去重并保持首次出现顺序，避免重复挂载同一 dataset。
     */
    public static String[] parseIds(String datasetIds) {
        if (datasetIds == null) {
            return new String[0];
        }
        String trimmed = datasetIds.trim();
        if (trimmed.isEmpty()) {
            return new String[0];
        }
        // 去掉 JSON 数组外层的方括号，后续仍按逗号拆分。
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        return Arrays.stream(trimmed.split(","))
                .map(String::trim)
                .map(item -> {
                    String id = item;
                    // 去掉 JSON 字符串元素两侧的双引号。
                    if (id.startsWith("\"") && id.endsWith("\"") && id.length() >= 2) {
                        id = id.substring(1, id.length() - 1).trim();
                    }
                    return id;
                })
                .filter(s -> !s.isEmpty())
                .distinct()
                .toArray(String[]::new);
    }

    /**
     * 把 token 数组解析成 run 级条目。
     *
     * @param tokens           经 {@link #parseIds} 拆分后的字符串，可能含非数字
     * @param kind             "dataset" 或 "manifest"，决定查哪一套编号空间
     * @param allowEmptyTokens manifest 路径允许空 token（静默跳过），dataset 路径不允许
     */
    public static void resolveRunLevelNumbers(
            String[] tokens,
            AgentRunDatasetRegistry registry,
            String runId,
            String kind,
            List<AgentRunDatasetEntry> resolved,
            List<Map<String, Object>> illegal,
            boolean allowEmptyTokens) {
        for (String token : tokens) {
            if (!allowEmptyTokens && (token == null || token.isBlank())) {
                continue;
            }
            int number;
            try {
                number = Integer.parseInt(token);
            } catch (NumberFormatException nfe) {
                // 非整数 token 无法对应 run 级编号，记入 illegal 并继续处理后续 token。
                illegal.add(Map.of("input", token, "reason", "not_an_integer"));
                continue;
            }
            Optional<AgentRunDatasetEntry> hit = "manifest".equals(kind)
                    ? registry.findManifestByNumber(runId, number)
                    : registry.findDatasetByNumber(runId, number);
            if (hit.isPresent()) {
                resolved.add(hit.get());
            } else {
                // 整数合法但当前 run 的对应编号空间里不存在该编号。
                illegal.add(Map.of(
                        "input", token,
                        "reason", "no_" + kind + "_with_this_run_level_number"
                ));
            }
        }
    }

    /**
     * 灵活标识解析：整数走现有方法；已登记的原始 dataset_id 按 originalId 取条目；
     * {@code ds_} 前缀且尚未挂载的标识写入未挂载列表。解析器不发远程请求。
     */
    public static FlexibleIdResolution resolveFlexibleIds(
            String[] tokens,
            AgentRunDatasetRegistry registry,
            String runId,
            String kind,
            boolean allowEmptyTokens) {
        List<AgentRunDatasetEntry> resolved = new ArrayList<>();
        List<Map<String, Object>> illegal = new ArrayList<>();
        List<String> unmounted = new ArrayList<>();
        if (tokens == null || tokens.length == 0) {
            return new FlexibleIdResolution(resolved, illegal, unmounted);
        }
        AgentRunDatasetSnapshot snapshot = registry.snapshot(runId);
        for (String token : tokens) {
            if (!allowEmptyTokens && (token == null || token.isBlank())) {
                continue;
            }
            if (token == null) {
                continue;
            }
            try {
                Integer.parseInt(token);
                resolveRunLevelNumbers(
                        new String[]{token}, registry, runId, kind, resolved, illegal, allowEmptyTokens);
                continue;
            } catch (NumberFormatException ignored) {
                // 非整数：再按原始标识或平台对象前缀分类。
            }
            Optional<AgentRunDatasetEntry> byOriginal = findByOriginalId(snapshot, kind, token);
            if (byOriginal.isPresent()) {
                resolved.add(byOriginal.get());
                continue;
            }
            if (!"manifest".equals(kind) && token.startsWith(PLATFORM_OBJECT_ID_PREFIX)) {
                if (!unmounted.contains(token)) {
                    unmounted.add(token);
                }
                continue;
            }
            illegal.add(Map.of(
                    "input", token,
                    "reason", "no_" + kind + "_with_this_original_id"
            ));
        }
        return new FlexibleIdResolution(resolved, illegal, unmounted);
    }

    private static Optional<AgentRunDatasetEntry> findByOriginalId(
            AgentRunDatasetSnapshot snapshot, String kind, String originalId) {
        if (snapshot == null || originalId == null) {
            return Optional.empty();
        }
        List<AgentRunDatasetEntry> pool = "manifest".equals(kind)
                ? snapshot.manifests()
                : snapshot.datasets();
        return pool.stream()
                .filter(entry -> originalId.equals(entry.originalId()))
                .findFirst();
    }

    /**
     * {@link #resolveFlexibleIds} 的归集结果。
     *
     * @param resolved                     已解析到的 run 级条目，顺序与入参中可解析 token 首次出现顺序一致
     * @param illegal                      无法解析的 token
     * @param unmountedPlatformObjectIds   尚未挂载的 {@code ds_} 标识，交给调用方挂载
     */
    public record FlexibleIdResolution(
            List<AgentRunDatasetEntry> resolved,
            List<Map<String, Object>> illegal,
            List<String> unmountedPlatformObjectIds) {
        public FlexibleIdResolution {
            resolved = List.copyOf(resolved);
            illegal = List.copyOf(illegal);
            unmountedPlatformObjectIds = List.copyOf(unmountedPlatformObjectIds);
        }
    }
}
