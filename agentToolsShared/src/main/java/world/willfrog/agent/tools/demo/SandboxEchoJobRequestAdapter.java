package world.willfrog.agent.tools.demo;

import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservation;
import world.willfrog.agent.tools.python.PythonSandboxJobRequestAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobRequestAdapter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;

/**
 * executeSandboxEcho 的请求适配器（演示补丁，只用于验收）。
 *
 * <p>与 executeQuery 的做法一致：沙箱 RPC 通道、canonical 规格、容量写入与恢复重放
 * 和 executePython 完全相同，这几段委托给 {@link PythonSandboxJobRequestAdapter}；
 * 本类只换工具名与恢复预览两处工具语义。</p>
 */
public final class SandboxEchoJobRequestAdapter implements SandboxJobRequestAdapter<ExecuteRequest> {

    private final PythonSandboxJobRequestAdapter protoMechanics = new PythonSandboxJobRequestAdapter();

    @Override
    public String toolName() {
        return SandboxEchoTool.TOOL_NAME;
    }

    @Override
    public CanonicalSandboxCreateSpec buildCanonicalSpec(ExecuteRequest request) {
        return protoMechanics.buildCanonicalSpec(request);
    }

    @Override
    public ExecuteRequest enrichWithCapacity(ExecuteRequest baseRequest,
                                             DataAnalysisReservation reservation,
                                             DataAnalysisEstimate estimate,
                                             CanonicalSandboxCreateSpec spec) {
        return protoMechanics.enrichWithCapacity(baseRequest, reservation, estimate, spec);
    }

    @Override
    public String durableCreateRequestJson(ExecuteRequest request) {
        return protoMechanics.durableCreateRequestJson(request);
    }

    @Override
    public String requestFingerprint(ExecuteRequest request) {
        return protoMechanics.requestFingerprint(request);
    }

    @Override
    public ExecuteRequest parseStoredCreateRequest(String createRequestJson) {
        return protoMechanics.parseStoredCreateRequest(createRequestJson);
    }

    @Override
    public String operationId(ExecuteRequest request) {
        return protoMechanics.operationId(request);
    }

    /** 恢复注入给模型看的载荷预览：生成脚本本身有界，直接按沙箱预览规则截断。 */
    @Override
    public String payloadPreview(String createRequestJson) {
        if (createRequestJson == null || createRequestJson.isBlank()) {
            return null;
        }
        return SandboxJobResponses.boundedPreview(parseStoredCreateRequest(createRequestJson).getCode());
    }
}
