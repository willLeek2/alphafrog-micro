package world.willfrog.agentlangchain.extension;

/**
 * 创建运行之前的受理扩展点。
 *
 * <p>生产源码只依赖这个接口。默认实现永远放行，并且不带任何控制记录：普通请求的行为与从前一致。
 * 验收构建里的实现读请求上下文里的预置数据编号与控制编号，按本泳道、本部署代际核对它们现在能不能用；
 * 带了编号但不可用时抛 {@link world.willfrog.agentlangchain.control.LangchainRunRejectedException}
 * 当场停下，不存在「预置数据不可用就照普通请求跑一遍」这条路。</p>
 */
public interface RunAdmissionExtension {

    /**
     * 受理一次创建请求。
     *
     * @param requestContextJson    请求上下文原文（未解析）
     * @param deploymentId          本进程所在泳道
     * @param deploymentGenerationId 本进程的部署代际
     * @return 受理结论；默认实现永远放行
     */
    AdmissionDecision admitRequestContext(String requestContextJson,
                                          String deploymentId,
                                          String deploymentGenerationId);

    /** 什么都不接管的默认实现。 */
    RunAdmissionExtension NONE = (requestContextJson, deploymentId, deploymentGenerationId) ->
            AdmissionDecision.admittedWithoutFixture(requestContextJson, deploymentId, deploymentGenerationId);
}
