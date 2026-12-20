package world.willfrog.alphafrogmicro.domestic.fetch.lane;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 仅当 {@code AF_LANE_TRAFFIC_SCOPE_ID} 为非空白时成立。
 * 主测试环境和生产进程该变量为空，不会装配本包下的 HTTP 入口。
 */
public class LaneTrafficScopePresentCondition implements Condition {

    static final String PROPERTY = "AF_LANE_TRAFFIC_SCOPE_ID";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String scope = context.getEnvironment().getProperty(PROPERTY);
        return scope != null && !scope.isBlank();
    }
}
