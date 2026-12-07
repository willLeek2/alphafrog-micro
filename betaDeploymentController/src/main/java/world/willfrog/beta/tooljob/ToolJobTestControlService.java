package world.willfrog.beta.tooljob;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import world.willfrog.beta.core.BetaDeploymentService;
import world.willfrog.beta.core.BetaDeploymentService.ToolJobTestTarget;
import world.willfrog.beta.core.ContainerRuntime;

@Service
@ConditionalOnProperty(prefix = "alphafrog.beta-controller.tool-job-test-control",
        name = "enabled", havingValue = "true")
public class ToolJobTestControlService {
    private final BetaDeploymentService deployments;

    public ToolJobTestControlService(BetaDeploymentService deployments) {
        this.deployments = deployments;
    }

    public RuntimeEvidence restartAgent(String deploymentId, String generationId) {
        return evidence(deployments.restartToolJobAgent(deploymentId, generationId));
    }

    private RuntimeEvidence evidence(ToolJobTestTarget target) {
        ContainerRuntime.ToolJobTestRuntime runtime = target.runtime();
        return new RuntimeEvidence(target.deploymentId(), target.trafficScopeId(), target.generationId(),
                target.gitCommit(), runtime.containerId(), runtime.running(), runtime.healthy(),
                runtime.durableRecoveryEnabled(), runtime.faultInjectionEnabled(), runtime.processHaltEnabled(),
                runtime.restartUnlessStopped(), runtime.restartCount(), runtime.startedAt());
    }

    public record RuntimeEvidence(String deploymentId, String trafficScopeId, String generationId,
                                  String gitCommit, String containerId, boolean running, boolean healthy,
                                  boolean durableRecoveryEnabled, boolean faultInjectionEnabled,
                                  boolean processHaltEnabled, boolean restartUnlessStopped,
                                  long restartCount, String startedAt) { }
}
