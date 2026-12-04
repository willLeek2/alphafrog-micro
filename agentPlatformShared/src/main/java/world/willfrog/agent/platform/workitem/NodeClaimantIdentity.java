package world.willfrog.agent.platform.workitem;

import java.util.UUID;

/**
 * 节点领取者标签：部署标识 ＋ 本次 JVM 启动生成的随机令牌。
 *
 * <p>标签只回答「这条领取是不是本进程写下的」，不再承担「旧执行者是否退出」的判断：
 * 那件事按租约到期与领取轮次条件更新决定，所以这里不读主机名、容器编号或宿主进程视图。</p>
 *
 * <p>随机令牌在同一部署内每次 JVM 启动都不同，用来区分前后两个进程；部署标识在同一部署
 * 重启前后不变，由调用方从部署身份来源取（{@code RunOwnershipGateway.requireIdentity()}），
 * 不取 {@code ProcessInstanceIdentity.value()} 里的主机名与进程号字段。</p>
 */
public final class NodeClaimantIdentity {
    private static final String PREFIX = "dual-pool-node:v5@";
    private static final String BOOT_TOKEN = UUID.randomUUID().toString().replace("-", "");

    private NodeClaimantIdentity() { }

    /**
     * 本进程写下的领取者标签。部署标识最长 63 字符、令牌固定 32 字符，
     * 加上前缀与分隔符不超过 114，落在数据库列的 128 上限内。
     */
    public static String claimant(String deploymentId) {
        if (deploymentId == null || deploymentId.isBlank()) {
            throw new IllegalArgumentException("节点领取缺少部署标识");
        }
        return PREFIX + deploymentId + "@" + BOOT_TOKEN;
    }

    /**
     * 这条领取是否由当前 JVM 写下：只比启动令牌，旧格式标签一律不是本进程。
     * 令牌每次启动随机生成，本身就唯一确定一个 JVM；部署标识是给人看的成分，不参与判定。
     */
    public static boolean isCurrentProcess(String claimant) {
        if (claimant == null || !claimant.startsWith(PREFIX)) return false;
        String[] fields = claimant.substring(PREFIX.length()).split("@", -1);
        return fields.length == 2 && !fields[0].isBlank()
                && fields[1].matches("[0-9a-f]{32}") && fields[1].equals(BOOT_TOKEN);
    }
}
