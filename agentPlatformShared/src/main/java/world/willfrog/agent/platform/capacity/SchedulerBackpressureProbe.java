package world.willfrog.agent.platform.capacity;

import world.willfrog.agent.platform.workitem.NodeWorkItemStore;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 读背压各项读数：数据库未完成工作项数、提示队列元素数、已预留未入队数、每个 Run 的未完成上限，
 * 以及本泳道的未完成数与暂停标记。
 *
 * <p>其中数据库读数要查库，所以整份快照带一层短缓存：默认 5 秒内重复调用返回同一个快照，避免指标
 * 抓取或诊断日志把库查穿。要拿最新值就调 {@link #refresh()}。</p>
 *
 * <p>提示队列的两个数由队列实现通过 {@link HintQueueDepthSource} 提供；内存队列是可丢的唤醒通道，
 * 这两个数只用于观测与背压，不用来判断有没有活。</p>
 *
 * <p>本泳道两个字段只在构造时给了容量存储与部署身份供应商才读；没给时显示为空（未知），
 * 不拿全局读数冒充本泳道读数。</p>
 */
public class SchedulerBackpressureProbe {

    private static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(5);

    private final NodeWorkItemStore store;
    private final SchedulerStateStore stateStore;
    private final Supplier<String> deploymentId;
    private final Supplier<String> laneTag;
    private final HintQueueDepthSource hintQueue;
    /** 每个 Run 的未完成工作项上限：按需取，不在这里冻结——这个值允许在运行期改。 */
    private final IntSupplier perRunUnfinishedLimit;
    /** 当前是否不限模式（两个水位都是 −1）：阈值可以热改，所以按需取，不在构造时定死。 */
    private final BooleanSupplier capacityUnlimited;
    private final Duration cacheTtl;

    private volatile SchedulerBackpressureSnapshot cached;

    public SchedulerBackpressureProbe(NodeWorkItemStore store,
                                      HintQueueDepthSource hintQueue,
                                      IntSupplier perRunUnfinishedLimit) {
        this(store, null, null, null, hintQueue, perRunUnfinishedLimit, DEFAULT_CACHE_TTL);
    }

    public SchedulerBackpressureProbe(NodeWorkItemStore store,
                                      HintQueueDepthSource hintQueue,
                                      IntSupplier perRunUnfinishedLimit,
                                      Duration cacheTtl) {
        this(store, null, null, null, hintQueue, perRunUnfinishedLimit, cacheTtl);
    }

    /** 带本泳道读数的默认缓存构造。 */
    public SchedulerBackpressureProbe(NodeWorkItemStore store,
                                      SchedulerStateStore stateStore,
                                      Supplier<String> deploymentId,
                                      Supplier<String> laneTag,
                                      HintQueueDepthSource hintQueue,
                                      IntSupplier perRunUnfinishedLimit) {
        this(store, stateStore, deploymentId, laneTag, hintQueue, perRunUnfinishedLimit,
                DEFAULT_CACHE_TTL);
    }

    /**
     * 完整构造：带本泳道读数。
     *
     * @param stateStore       容量状态存储；为空时不读本泳道暂停标记
     * @param deploymentId     本进程部署标识供应商；为空时不读本泳道未完成数
     * @param laneTag          本进程泳道标签供应商；为空表示主环境
     */
    public SchedulerBackpressureProbe(NodeWorkItemStore store,
                                      SchedulerStateStore stateStore,
                                      Supplier<String> deploymentId,
                                      Supplier<String> laneTag,
                                      HintQueueDepthSource hintQueue,
                                      IntSupplier perRunUnfinishedLimit,
                                      Duration cacheTtl) {
        this(store, stateStore, deploymentId, laneTag, hintQueue, perRunUnfinishedLimit,
                () -> false, cacheTtl);
    }

    /** 带本泳道读数与「当前是否不限」运行期供应器的默认缓存构造。 */
    public SchedulerBackpressureProbe(NodeWorkItemStore store,
                                      SchedulerStateStore stateStore,
                                      Supplier<String> deploymentId,
                                      Supplier<String> laneTag,
                                      HintQueueDepthSource hintQueue,
                                      IntSupplier perRunUnfinishedLimit,
                                      BooleanSupplier capacityUnlimited) {
        this(store, stateStore, deploymentId, laneTag, hintQueue, perRunUnfinishedLimit,
                capacityUnlimited, DEFAULT_CACHE_TTL);
    }

    /**
     * 完整构造：带本泳道读数与「当前是否不限」的运行期供应器。
     *
     * @param capacityUnlimited 当前两个水位是否都为 −1；不限时本泳道暂停标记显示为空（未知），
     *                          不拿容量行里留下的旧值冒充当前判定
     */
    public SchedulerBackpressureProbe(NodeWorkItemStore store,
                                      SchedulerStateStore stateStore,
                                      Supplier<String> deploymentId,
                                      Supplier<String> laneTag,
                                      HintQueueDepthSource hintQueue,
                                      IntSupplier perRunUnfinishedLimit,
                                      BooleanSupplier capacityUnlimited,
                                      Duration cacheTtl) {
        if (store == null) {
            throw new IllegalArgumentException("工作项存储不能为空");
        }
        if (perRunUnfinishedLimit == null) {
            throw new IllegalArgumentException("每个 Run 的未完成工作项上限取不到");
        }
        this.store = store;
        this.stateStore = stateStore;
        this.deploymentId = deploymentId;
        this.laneTag = laneTag;
        this.hintQueue = hintQueue == null ? HintQueueDepthSource.empty() : hintQueue;
        this.perRunUnfinishedLimit = perRunUnfinishedLimit;
        this.capacityUnlimited = capacityUnlimited == null ? () -> false : capacityUnlimited;
        this.cacheTtl = cacheTtl == null ? DEFAULT_CACHE_TTL : cacheTtl;
    }

    /** 读一次快照；缓存没到期就直接返回上一次的读数。 */
    public SchedulerBackpressureSnapshot snapshot() {
        SchedulerBackpressureSnapshot current = cached;
        if (current != null && current.takenAt().plus(cacheTtl).isAfter(OffsetDateTime.now())) {
            return current;
        }
        return refresh();
    }

    /** 强制重新读一次。 */
    public SchedulerBackpressureSnapshot refresh() {
        Integer laneUnfinished = null;
        Boolean laneAddPaused = null;
        String lane = laneTag == null ? null : laneTag.get();
        String deployment = deploymentId == null ? null : deploymentId.get();
        if (deployment != null && !deployment.isBlank()) {
            laneUnfinished = store.countUnfinishedByDeployment(deployment, lane);
            // 不限模式下判定语句与容量行都不再更新，行里留着的是上一次判定时的旧值；
            // 这时本泳道暂停标记报空（未知），不拿旧值冒充当前状态。
            if (stateStore != null && !capacityUnlimited.getAsBoolean()) {
                SchedulerCapacityState capacity = stateStore.loadCapacity(
                        SchedulerCapacityScope.scopeKey(lane));
                laneAddPaused = capacity == null ? null : capacity.paused();
            }
        }
        SchedulerBackpressureSnapshot fresh = new SchedulerBackpressureSnapshot(
                store.countUnfinished(),
                hintQueue.hintQueueDepth(),
                hintQueue.reservedNotEnqueued(),
                perRunUnfinishedLimit.getAsInt(),
                store.maxUnfinishedPerRun(),
                laneUnfinished,
                laneAddPaused,
                OffsetDateTime.now());
        cached = fresh;
        return fresh;
    }

    public int perRunUnfinishedLimit() {
        return perRunUnfinishedLimit.getAsInt();
    }
}
