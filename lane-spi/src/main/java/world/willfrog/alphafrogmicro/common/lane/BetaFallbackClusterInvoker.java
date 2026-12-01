package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.RegistryConstants;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.rpc.cluster.support.AbstractClusterInvoker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 外层选路：测试分组带当前官方标签的实例 → 测试分组无标签实例 → 临时去掉官方标签后的
 * 生产分组实例。测试分组是否为空看该侧 {@link Directory#list(Invocation)} 路由后的列表。
 *
 * <p>进入生产分组前把线程里的流量范围清掉，因为内层 {@link LaneConsumerHopFilter}
 * 会按 {@link LaneContext} 把 {@code dubbo.tag} 写回去。调用结束后恢复进入前的范围。
 * 业务超时和调用失败不转到生产。</p>
 */
public final class BetaFallbackClusterInvoker<T> extends AbstractClusterInvoker<T> {

    private static final Logger log = LoggerFactory.getLogger(BetaFallbackClusterInvoker.class);

    public BetaFallbackClusterInvoker(Directory<T> directory) {
        super(directory);
    }

    @Override
    protected Result doInvoke(Invocation invocation, List<Invoker<T>> invokers, LoadBalance loadbalance)
            throws RpcException {
        ClusterInvoker<T> beta = findByRegistryCluster(invokers, RegistryDefaultFlagRules.BETA_ID);
        ClusterInvoker<T> production = findByRegistryCluster(invokers, RegistryDefaultFlagRules.PRODUCTION_ID);
        String trafficScopeOnEntry = LaneContext.trafficScopeId();
        String tagOnEntry = currentDubboTag(invocation);
        writeOfficialTag(invocation);
        if (beta != null && hasRoutedProviders(beta, invocation)) {
            logRoutedCall(beta, "beta", trafficScopeOnEntry, tagOnEntry, invocation);
            return beta.invoke(invocation);
        }
        if (production == null) {
            throw new RpcException(
                    RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER,
                    "No provider in beta or production registry for " + getInterface());
        }
        String previous = LaneContext.trafficScopeId();
        try {
            LaneContext.clear();
            writeOfficialTag(invocation);
            if (beta != null) {
                logRoutedCall(production, "production", trafficScopeOnEntry, tagOnEntry, invocation);
            }
            return production.invoke(invocation);
        } finally {
            LaneContext.restore(previous);
        }
    }

    private void logRoutedCall(
            ClusterInvoker<T> chosen,
            String side,
            String trafficScopeOnEntry,
            String tagOnEntry,
            Invocation invocation) {
        log.info(
                "betaFallback interface={} side={} trafficScopeOnEntry={} tagOnEntry={} dubboTag={} addresses={}",
                getInterface().getName(),
                side,
                trafficScopeOnEntry,
                tagOnEntry,
                currentDubboTag(invocation),
                routedAddresses(chosen, invocation));
    }

    private static String currentDubboTag(Invocation invocation) {
        String fromInvocation = invocation == null ? null : invocation.getAttachment(LaneContext.DUBBO_TAG_KEY);
        if (fromInvocation != null) {
            return fromInvocation;
        }
        return RpcContext.getClientAttachment().getAttachment(LaneContext.DUBBO_TAG_KEY);
    }

    static List<String> routedAddresses(ClusterInvoker<?> clusterInvoker, Invocation invocation) {
        if (clusterInvoker == null) {
            return List.of();
        }
        Directory<?> directory = clusterInvoker.getDirectory();
        if (directory == null) {
            return List.of();
        }
        try {
            List<? extends Invoker<?>> listed = directory.list(invocation);
            if (listed == null || listed.isEmpty()) {
                return List.of();
            }
            List<String> addresses = new ArrayList<>(listed.size());
            for (Invoker<?> invoker : listed) {
                if (invoker == null || invoker.getUrl() == null) {
                    continue;
                }
                addresses.add(invoker.getUrl().getAddress());
            }
            return addresses;
        } catch (RpcException exception) {
            if (exception.isNoInvokerAvailableAfterFilter() || exception.isForbidden()) {
                return List.of();
            }
            throw exception;
        }
    }

    static void writeOfficialTag(Invocation invocation) {
        String tag = LaneContext.officialDubboTag();
        if (tag == null) {
            RpcContext.getClientAttachment().removeAttachment(LaneContext.DUBBO_TAG_KEY);
            if (invocation != null) {
                invocation.setAttachment(LaneContext.DUBBO_TAG_KEY, null);
            }
            return;
        }
        RpcContext.getClientAttachment().setAttachment(LaneContext.DUBBO_TAG_KEY, tag);
        if (invocation != null) {
            invocation.setAttachment(LaneContext.DUBBO_TAG_KEY, tag);
        }
    }

    static <T> boolean hasRoutedProviders(ClusterInvoker<T> clusterInvoker, Invocation invocation) {
        Directory<T> directory = clusterInvoker.getDirectory();
        if (directory == null) {
            return false;
        }
        try {
            List<Invoker<T>> listed = directory.list(invocation);
            return listed != null && !listed.isEmpty();
        } catch (RpcException exception) {
            // DynamicDirectory 在测试分组无提供者时抛 FORBIDDEN_EXCEPTION，与空列表同义。
            if (exception.isNoInvokerAvailableAfterFilter() || exception.isForbidden()) {
                return false;
            }
            throw exception;
        }
    }

    @SuppressWarnings("unchecked")
    static <T> ClusterInvoker<T> findByRegistryCluster(List<Invoker<T>> invokers, String registryCluster) {
        if (invokers == null || registryCluster == null) {
            return null;
        }
        for (Invoker<T> invoker : invokers) {
            ClusterInvoker<T> cluster = asClusterInvoker(invoker);
            if (cluster == null) {
                continue;
            }
            if (registryCluster.equals(registryIdOf(registryClusterOf(cluster)))) {
                return cluster;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> ClusterInvoker<T> asClusterInvoker(Invoker<T> invoker) {
        if (invoker instanceof ClusterInvoker<?> cluster) {
            return (ClusterInvoker<T>) cluster;
        }
        return null;
    }

    private static String registryClusterOf(ClusterInvoker<?> cluster) {
        String fromRegistry = parameter(cluster.getRegistryUrl(), RegistryConstants.REGISTRY_CLUSTER_KEY);
        if (fromRegistry != null) {
            return fromRegistry;
        }
        return parameter(cluster.getUrl(), RegistryConstants.REGISTRY_CLUSTER_KEY);
    }

    /**
     * 服务发现把注册中心 id 和 Nacos 命名空间拼成 {@code beta:public}、{@code production:public}。
     * 选路只使用冒号前面的注册中心 id，没有冒号时整段就是 id。
     */
    static String registryIdOf(String registryCluster) {
        if (registryCluster == null || registryCluster.isBlank()) {
            return null;
        }
        int colon = registryCluster.indexOf(':');
        String id = colon < 0 ? registryCluster : registryCluster.substring(0, colon);
        return id.isBlank() ? null : id;
    }

    private static String parameter(URL url, String key) {
        if (url == null) {
            return null;
        }
        String value = url.getParameter(key);
        return value == null || value.isBlank() ? null : value;
    }
}
