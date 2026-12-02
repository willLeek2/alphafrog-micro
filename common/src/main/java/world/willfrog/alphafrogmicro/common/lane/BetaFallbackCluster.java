package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.support.AbstractClusterInvoker;
import org.apache.dubbo.rpc.cluster.support.wrapper.AbstractCluster;

/**
 * 双订阅时的外层集群。内层每个注册中心仍走 failover；本集群按测试分组是否有路由后的
 * 实例决定要不要转到生产分组。
 */
public final class BetaFallbackCluster extends AbstractCluster {

    public static final String NAME = "betaFallback";

    @Override
    protected <T> AbstractClusterInvoker<T> doJoin(Directory<T> directory) throws RpcException {
        return new BetaFallbackClusterInvoker<>(directory);
    }
}
