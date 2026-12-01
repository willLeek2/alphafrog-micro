package world.willfrog.alphafrogmicro.common.lane;

/**
 * 按进程流量范围给队列名和路由键追加后缀。
 *
 * <p>空白范围以及部署主范围 {@code main-beta}、{@code stable} 保持原名。
 * 其它范围在原名后面追加 {@code .} 与范围标识。交换机名称不走这个方法。</p>
 */
public final class LaneQueueNames {

    private LaneQueueNames() {
    }

    public static String qualify(String baseName, String trafficScopeId) {
        if (baseName == null) {
            return null;
        }
        if (trafficScopeId == null || trafficScopeId.isBlank()) {
            return baseName;
        }
        String scope = trafficScopeId.trim();
        if (scope.isEmpty() || LaneContext.isDeploymentMainScope(scope)) {
            return baseName;
        }
        return baseName + "." + scope;
    }
}
