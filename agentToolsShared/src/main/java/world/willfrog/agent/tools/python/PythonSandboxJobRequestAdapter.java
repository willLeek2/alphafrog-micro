package world.willfrog.agent.tools.python;

import com.google.protobuf.util.JsonFormat;
import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.tools.sandboxjob.SandboxJobRequestAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;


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
     * 把锚点里冻存的 createRequestJson 解析回创建请求，供 PREPARING 恢复重放。
     *
     * <p>这里必须容忍未知字段（{@code ignoringUnknownFields}）：部署本版本之前落库的派发
     * 证明里，createRequestJson 还是旧的 28 字段形态，带着 13 个已从协议删除的键
     * （datasetId、files、capacityUnits、timeoutMillis、codeHash 等）。JsonFormat 默认
     * 遇到不认识的键会直接抛异常，不容忍的话，崩溃恢复会把本该原样重放的成员当成
     * 「没有可信请求」去走取消墓碑。保留字段在新旧 JSON 里的键名与值一一对应，所以丢掉
     * 未知键之后重放的请求仍然是完整的新形态，一个保留字段都不会少。</p>
     */
    @Override
    public ExecuteRequest parseStoredCreateRequest(String createRequestJson) {
        try {
            ExecuteRequest.Builder builder = ExecuteRequest.newBuilder();
            JsonFormat.parser().ignoringUnknownFields().merge(createRequestJson, builder);
            return builder.build();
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
