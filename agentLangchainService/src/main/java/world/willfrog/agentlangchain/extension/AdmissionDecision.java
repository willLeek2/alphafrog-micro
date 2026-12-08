package world.willfrog.agentlangchain.extension;

import java.util.List;

/**
 * 一次创建请求的受理结论。
 *
 * <p>一次调用就带回受理方需要知道的全部东西：收到的请求上下文原文、本进程的部署标识与部署代际、
 * 是否放行，以及验收控制记录的编号信息。默认实现永远放行、不带任何控制记录，所以普通请求拿到的
 * 就是「原样受理」这一个结论。</p>
 *
 * @param admitted                是否放行
 * @param requestContextJson      收到的请求上下文原文
 * @param deploymentId            本进程所在泳道
 * @param deploymentGenerationId  本进程的部署代际
 * @param fixtureId               受理的预置数据编号；没有就是 null
 * @param scenarioId              受理的场景名；没有就是 null
 * @param controlIds              这次请求带上的验收控制记录编号；没有就是空列表
 */
public record AdmissionDecision(boolean admitted,
                                String requestContextJson,
                                String deploymentId,
                                String deploymentGenerationId,
                                String fixtureId,
                                String scenarioId,
                                List<String> controlIds) {

    public AdmissionDecision {
        controlIds = controlIds == null ? List.of() : List.copyOf(controlIds);
    }

    /** 普通请求的受理结论：原样放行，不带预置数据也不带控制记录。 */
    public static AdmissionDecision admittedWithoutFixture(String requestContextJson,
                                                           String deploymentId,
                                                           String deploymentGenerationId) {
        return new AdmissionDecision(true, requestContextJson, deploymentId, deploymentGenerationId,
                null, null, List.of());
    }
}
