package world.willfrog.agent.platform.workitem;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 领取者标签只回答「这条领取是不是本进程写下的」：部署标识加本次 JVM 启动的随机令牌，
 * 不含主机名、容器编号与宿主进程号。
 */
class NodeClaimantIdentityTest {

    @Test
    void claimantCarriesTheDeploymentAndThisBootsToken() {
        String claimant = NodeClaimantIdentity.claimant("beta-test");
        assertThat(claimant).startsWith("dual-pool-node:v5@beta-test@");
        assertThat(claimant).matches("dual-pool-node:v5@beta-test@[0-9a-f]{32}");
        assertThat(NodeClaimantIdentity.isCurrentProcess(claimant)).isTrue();
    }

    /** 同一进程内重复取标签得到同一个值：领取代际转交与续租都按它比对。 */
    @Test
    void claimantIsStableWithinOneProcess() {
        assertThat(NodeClaimantIdentity.claimant("beta-test"))
                .isEqualTo(NodeClaimantIdentity.claimant("beta-test"));
    }

    /** 同一部署的前后两个进程靠令牌区分：令牌不同就不是本进程写下的领取。 */
    @Test
    void anotherBootInTheSameDeploymentIsNotThisProcess() {
        String own = NodeClaimantIdentity.claimant("beta-test");
        String token = own.substring(own.lastIndexOf('@') + 1);
        String otherBoot = "dual-pool-node:v5@beta-test@" + ("0".repeat(32).equals(token)
                ? "1".repeat(32) : "0".repeat(32));
        assertThat(NodeClaimantIdentity.isCurrentProcess(otherBoot)).isFalse();
    }

    /** 旧版标签一律不是本进程：退出判断已经不看它们，重排与接管按租约与代际决定。 */
    @Test
    void legacyLabelsAreNeverThisProcess() {
        assertThat(NodeClaimantIdentity.isCurrentProcess(
                "dual-pool-node:v4@instance@abcdef012345@" + "a".repeat(32))).isFalse();
        assertThat(NodeClaimantIdentity.isCurrentProcess(
                "dual-pool-node:v3@" + "a".repeat(32) + "@" + "b".repeat(32) + "@123@1700000000000@abc"))
                .isFalse();
        assertThat(NodeClaimantIdentity.isCurrentProcess("old-process")).isFalse();
    }

    @Test
    void missingOrMalformedLabelIsNotThisProcess() {
        assertThat(NodeClaimantIdentity.isCurrentProcess(null)).isFalse();
        assertThat(NodeClaimantIdentity.isCurrentProcess("")).isFalse();
        assertThat(NodeClaimantIdentity.isCurrentProcess("dual-pool-node:v5@beta-test")).isFalse();
        assertThat(NodeClaimantIdentity.isCurrentProcess("dual-pool-node:v5@@")).isFalse();
        assertThat(NodeClaimantIdentity.isCurrentProcess(
                "dual-pool-node:v5@beta-test@short")).isFalse();
        assertThat(NodeClaimantIdentity.isCurrentProcess(
                "dual-pool-node:v5@beta-test@" + "a".repeat(32) + "@extra")).isFalse();
    }

    /**
     * 部署标识最长 64 字符时标签仍落在数据库列的 128 上限内。
     *
     * <p>上限取自 {@code DeploymentIdentity.requireDeploymentId} 的校验模式，所以这里先让那条
     * 校验认下这个长度，再算标签长度，避免注释里的数字与真实校验各说各话。</p>
     */
    @Test
    void longestDeploymentStillFitsTheColumn() {
        String deployment = "b" + "a".repeat(62) + "c";
        assertThat(deployment).hasSize(64);
        assertThat(DeploymentIdentity.requireDeploymentId(deployment)).isEqualTo(deployment);
        String claimant = NodeClaimantIdentity.claimant(deployment);
        assertThat(claimant).hasSize(115);
        assertThat(claimant.length()).isLessThanOrEqualTo(128);
        assertThat(NodeClaimantIdentity.isCurrentProcess(claimant)).isTrue();
    }

    @Test
    void claimWithoutADeploymentIsRejected() {
        assertThatThrownBy(() -> NodeClaimantIdentity.claimant(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NodeClaimantIdentity.claimant("  "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
