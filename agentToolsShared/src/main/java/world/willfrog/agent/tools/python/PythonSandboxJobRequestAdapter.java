package world.willfrog.agent.tools.python;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.util.JsonFormat;
import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.tools.sandboxjob.SandboxJobRequestAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;

import java.util.Set;


/**
 * executePython 的请求适配器：ExecuteRequest 的精简派发、指纹读取与恢复重放。
 *
 * <p>V1.5 需求 02 第七步起，请求本体只带幂等键（操作号与请求指纹）和核心运行参数
 * （资源档位与内存上限），不再把代码哈希、数据集摘要等规范字段写进请求：规范规格
 * 只随派发证明持久化，崩溃恢复、按操作号取消与收结果都拿证明核对身份。恢复重放按
 * 证明里冻存的 createRequestJson 反序列化。</p>
 */
public final class PythonSandboxJobRequestAdapter implements SandboxJobRequestAdapter<ExecuteRequest> {

    @Override
    public String toolName() {
        return ToolJobAnchor.EXECUTE_PYTHON_TOOL;
    }

    /**
     * 把幂等键与核心运行参数写进真正发送给 Sandbox 的请求。
     *
     * <p>V1.5 需求 02 第七步起请求只写四项：操作号与请求指纹是幂等键（沙箱按操作号绑定并
     * 比对指纹，不再重算），资源档位与内存上限是沙箱起容器的直接输入。规范规格（代码哈希、
     * 数据集摘要、预估值等）不再进请求，只随派发证明持久化，用于崩溃恢复时核对身份与修复判重。</p>
     */
    @Override
    public ExecuteRequest enrichForDispatch(ExecuteRequest baseRequest,
                                            DataAnalysisEstimate estimate,
                                            CanonicalSandboxCreateSpec spec) {
        return baseRequest.toBuilder()
                .setOperationId(spec.operationId())
                .setRequestFingerprint(spec.requestFingerprint())
                .setResourceClass(estimate.resourceClass().name())
                .setMemoryLimitBytes(spec.memoryLimitBytes())
                .build();
    }

    @Override
    public String requestFingerprint(ExecuteRequest request) {
        return request.getRequestFingerprint();
    }

    @Override
    public String operationId(ExecuteRequest request) {
        return request.getOperationId();
    }

    @Override
    public String durableCreateRequestJson(ExecuteRequest request) {
        try {
            return JsonFormat.printer().omittingInsignificantWhitespace().print(request);
        } catch (Exception e) {
            throw new IllegalStateException("完整 Sandbox 创建请求写不成 JSON", e);
        }
    }

    /**
     * 只在树层面删除、随后交给严格解析的历史键：协议精简时删除并保留（reserved）的 13 个
     * 字段在 JSON 里的键名。部署本版本之前落库的派发证明里，createRequestJson 还是旧的
     * 28 字段形态，带着这些键；它们在协议里已经没有定义，只能先删掉再解析。
     */
    static final Set<String> REMOVED_LEGACY_JSON_KEYS = Set.of(
            "datasetId", "files", "estimatedRows", "estimatedBytes", "fileCount", "capacityUnits",
            "timeoutMillis", "runtimeEnvironmentVersion", "canonicalSpecSchemaVersion", "codeHash",
            "immutableDatasetSnapshotDigest", "librariesDigest", "sandboxOptionsDigest");

    /** 只用于读取与修剪冻存 JSON 的树，不承担任何业务序列化。 */
    private static final ObjectMapper STORED_JSON_TREE = new ObjectMapper();

    /**
     * 把锚点里冻存的 createRequestJson 解析回创建请求，供 PREPARING 恢复重放。
     *
     * <p>兼容范围刻意收窄到「明确列出的 13 个历史键」：先把它们从 JSON 树里删掉，再用
     * 严格模式（不忽略未知字段）解析。这样部署前的 28 字段记录仍能重放，而任何别的未知
     * 键——包括保留字段拼错、以后重构留下的错键——都会解析失败，恢复流程按「请求不可信」
     * 处理，不会拿着一份丢了代码或运行参数的请求去创建任务。</p>
     *
     * <p>解析成功还不够：严格解析对「缺少 code 键」是宽容的（协议里字符串默认为空），
     * 所以这里再校验代码非空，避免恢复流程创建出一个空脚本任务、最后向模型返回
     * 「执行成功但没有输出」。</p>
     */
    @Override
    public ExecuteRequest parseStoredCreateRequest(String createRequestJson) {
        try {
            JsonNode tree = STORED_JSON_TREE.readTree(createRequestJson);
            if (!(tree instanceof ObjectNode object)) {
                throw new IllegalStateException("stored create request is not a JSON object");
            }
            object.remove(REMOVED_LEGACY_JSON_KEYS);
            ExecuteRequest.Builder builder = ExecuteRequest.newBuilder();
            JsonFormat.parser().merge(STORED_JSON_TREE.writeValueAsString(object), builder);
            ExecuteRequest request = builder.build();
            if (request.getCode().isBlank()) {
                throw new IllegalStateException("stored create request carries no code");
            }
            return request;
        } catch (Exception parseFailure) {
            throw new IllegalStateException("stored create request could not be replayed", parseFailure);
        }
    }

    /** 恢复注入给模型看的载荷预览：有界截断的原代码（与终态预览同一 16KB UTF-8 安全截断）。 */
    @Override
    public String payloadPreview(String createRequestJson) {
        if (createRequestJson == null || createRequestJson.isBlank()) {
            return null;
        }
        // 预览截断算法全仓库只有 SandboxJobResponses.boundedPreview 一份。
        return SandboxJobResponses.boundedPreview(parseStoredCreateRequest(createRequestJson).getCode());
    }
}
