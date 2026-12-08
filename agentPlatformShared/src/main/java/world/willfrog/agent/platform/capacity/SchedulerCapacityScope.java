package world.willfrog.agent.platform.capacity;

/**
 * 调度容量状态的作用域键。
 *
 * <p>主环境（进程没有泳道标签）用 {@link #GLOBAL}；测试泳道用 {@code LANE:<泳道标签>}。
 * 键只由泳道决定，不与部署标识拼接：一个泳道同一时刻只应有一个进程在服务，部署滚动时新旧两代
 * 短暂并存也应当共用同一条容量记录，否则两代各自记一份，暂停与恢复会互相看不见。</p>
 */
public final class SchedulerCapacityScope {

    /** 主环境的作用域键。 */
    public static final String GLOBAL = "GLOBAL";

    /** 泳道作用域的前缀。 */
    public static final String LANE_PREFIX = "LANE:";

    private SchedulerCapacityScope() {
    }

    /** 按进程泳道标签得到作用域键；泳道为空时是 {@link #GLOBAL}。 */
    public static String scopeKey(String laneTag) {
        if (laneTag == null || laneTag.isBlank()) {
            return GLOBAL;
        }
        return LANE_PREFIX + laneTag;
    }
}
