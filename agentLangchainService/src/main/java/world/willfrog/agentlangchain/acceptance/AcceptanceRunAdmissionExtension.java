package world.willfrog.agentlangchain.acceptance;

import org.springframework.stereotype.Component;
import world.willfrog.agentlangchain.extension.AdmissionDecision;
import world.willfrog.agentlangchain.extension.RunAdmissionExtension;

import java.util.List;
import java.util.Optional;

/**
 * 验收构建里的受理扩展：按请求上下文里的夹具编号与控制编号，核对它们在本泳道、本部署代际
 * 现在能不能用。
 *
 * <p>两道门都要过：夹具门管冻结计划与模型脚本，控制门管不接管模型回复的控制记录。带了编号但
 * 不可用时两道门自己抛拒绝，调用方就此停下，不存在「夹具不可用就照普通请求跑一遍」这条路。
 * 不带编号的请求连夹具表都不查，行为与从前一致。</p>
 */
@Component
public class AcceptanceRunAdmissionExtension implements RunAdmissionExtension {

    private final AcceptanceFixtureGate fixtureGate;
    private final AcceptanceControlGate controlGate;

    public AcceptanceRunAdmissionExtension(AcceptanceFixtureGate fixtureGate,
                                           AcceptanceControlGate controlGate) {
        this.fixtureGate = fixtureGate;
        this.controlGate = controlGate;
    }

    @Override
    public AdmissionDecision admitRequestContext(String requestContextJson,
                                                 String deploymentId,
                                                 String deploymentGenerationId) {
        Optional<AcceptanceFixtureRow> fixture =
                fixtureGate.admitRequestContext(requestContextJson, deploymentId, deploymentGenerationId);
        Optional<AcceptanceFixtureRow> control =
                controlGate.admitRequestContext(requestContextJson, deploymentId, deploymentGenerationId);
        return new AdmissionDecision(
                true,
                requestContextJson,
                deploymentId,
                deploymentGenerationId,
                fixture.map(AcceptanceFixtureRow::fixtureId).orElse(null),
                fixture.map(AcceptanceFixtureRow::scenarioId).orElse(null),
                control.map(row -> List.of(row.fixtureId())).orElse(List.of()));
    }
}
