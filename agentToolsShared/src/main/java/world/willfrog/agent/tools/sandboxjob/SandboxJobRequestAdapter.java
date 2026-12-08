package world.willfrog.agent.tools.sandboxjob;

import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservation;

import java.util.Objects;

/**
 * 请求适配器：把工具入参变成可幂等、可重放、可指纹的创建请求。
 *
 * <p>生命周期框架只通过本接口接触创建请求：规范化规格进锚点（恢复时核对任务身份）、
 * 请求指纹绑定入参（防同一 operationId 被不同请求复用）、PREPARING 恢复时按
 * createRequestJson 重放。一个工具一套实现。</p>
 *
 * @param <REQ> 工具的沙箱创建请求类型（对框架不透明）
 */
public interface SandboxJobRequestAdapter<REQ> {

    /** 本适配器服务的工具名，与工具注册表里的名字一致。 */
    String toolName();

    /** 从创建请求导出规范化规格：容量估算、名额预留与恢复核对都用这同一份。 */
    CanonicalSandboxCreateSpec buildCanonicalSpec(REQ request);

    /** 把容量准入结果与 canonical 身份写进真正发送给沙箱的请求（名额预留之后调用）。 */
    REQ enrichWithCapacity(REQ request, DataAnalysisReservation reservation,
                           DataAnalysisEstimate estimate, CanonicalSandboxCreateSpec spec);

    /** 请求指纹：绑定本次入参，阻止同一 operationId 被不同请求复用。 */
    String requestFingerprint(REQ request);

    /** 可重放的完整创建请求；不支持持久重放的既有工具返回 null。 */
    default String durableCreateRequestJson(REQ request) {
        return null;
    }

    /** 把锚点里冻存的 createRequestJson 解析回创建请求，供 PREPARING 恢复重放。 */
    REQ parseStoredCreateRequest(String createRequestJson);

    /** 创建请求里的外部作业身份；恢复时用它核对冻存的请求属于这一次调用。 */
    String operationId(REQ request);

    /**
     * 冻存的完整创建请求是否仍属于这次调用：解析得出来，且操作号与请求指纹都一致。
     *
     * <p>身份校验放在适配器里，恢复链路只依赖 {@link SandboxJobPort} 与适配器，不直接认识
     * 某个沙箱工具自己的 RPC 类型。解析失败或字段对不上都返回 false，调用方按不可重放处理。</p>
     */
    default boolean durableIdentityMatches(String createRequestJson, String operationId,
                                           String requestFingerprint) {
        if (createRequestJson == null || createRequestJson.isBlank()) {
            return false;
        }
        REQ request;
        try {
            request = parseStoredCreateRequest(createRequestJson);
        } catch (RuntimeException malformed) {
            return false;
        }
        return Objects.equals(operationId == null ? "" : operationId, operationId(request))
                && Objects.equals(requestFingerprint == null ? "" : requestFingerprint,
                        requestFingerprint(request));
    }

    /** 恢复注入结果时给模型看的载荷预览（截断后的代码或语句文本）。 */
    String payloadPreview(String createRequestJson);
}
