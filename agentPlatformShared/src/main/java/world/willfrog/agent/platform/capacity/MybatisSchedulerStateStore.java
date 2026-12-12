package world.willfrog.agent.platform.capacity;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.agent.platform.mapper.SchedulerStateMapper;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link SchedulerStateStore} 的 MyBatis 实现。
 *
 * <p>容量判定是一条带 {@code INSERT ... ON CONFLICT ... DO UPDATE ... RETURNING} 的语句：
 * 计数、读旧标记、算新标记、写回在同一句里完成，由数据库对同一作用域键的行锁串行。没有
 * 「读—判定—写」三步之间的窗口，也就不需要调用方先锁行。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MybatisSchedulerStateStore implements SchedulerStateStore {

    /** 全局容量状态固定一条记录，作用域就是它。 */
    public static final String GLOBAL_SCOPE = SchedulerCapacityScope.GLOBAL;

    private final SchedulerStateMapper mapper;

    /** 已经做过一次预读的作用域：预读之后不再重复读，稳态每个回合只剩判定语句一条写库动作。 */
    private final Set<String> scopePreReadDone = ConcurrentHashMap.newKeySet();

    @Override
    public SchedulerCapacityState loadCapacity() {
        return loadCapacity(GLOBAL_SCOPE);
    }

    @Override
    public SchedulerCapacityState loadCapacity(String scopeKey) {
        return mapper.loadCapacityState(scopeKey);
    }

    @Override
    @Transactional
    public SchedulerPauseDecision decideAndRecord(String deploymentId, String laneTag,
                                                  int highWatermark, int lowWatermark) {
        if (deploymentId == null || deploymentId.isBlank()) {
            throw new IllegalArgumentException("部署标识不能为空");
        }
        String scopeKey = SchedulerCapacityScope.scopeKey(laneTag);
        warnIfScopeMissing(scopeKey);
        SchedulerCapacityState stored = mapper.decideAndRecord(
                scopeKey, deploymentId, laneTag, highWatermark, lowWatermark);
        if (stored == null) {
            throw new IllegalStateException("容量状态判定没有返回结果行: scope=" + scopeKey);
        }
        boolean changed = Boolean.TRUE.equals(stored.getLastFlip());
        SchedulerPauseDecision decision = new SchedulerPauseDecision(
                stored.paused(), changed,
                stored.getUnfinishedCount() == null ? 0L : stored.getUnfinishedCount(),
                highWatermark, lowWatermark);
        log.debug("新增暂停判定: scope={} {}", scopeKey, decision.describe());
        return decision;
    }

    /**
     * 作用域第一次出现时预读一次容量行，缺行就告警：迁移里已经写好 GLOBAL 行，缺了说明库被改过。
     * 判定语句会自动建行继续工作，但这条日志要让人能发现。
     *
     * <p>不论行是否存在，第一次预读之后都把这个作用域记为已见过，以后不再预读：稳态每个回合
     * 只有判定语句一条。代价是作用域行在本进程第一次判定之后被删除时，本进程不会再告警
     * （下一次判定自动建行），重启后的进程会再告警一次；这条限制写在预审包的限制清单里。</p>
     */
    private void warnIfScopeMissing(String scopeKey) {
        if (!scopePreReadDone.add(scopeKey)) {
            return;
        }
        if (mapper.loadCapacityState(scopeKey) == null) {
            log.warn("调度容量状态行不存在，判定语句将自动按默认值建行: scope={}", scopeKey);
        }
    }

    @Override
    public long advanceRound(SchedulerRoundScope scope) {
        if (scope == null) {
            throw new IllegalArgumentException("轮转作用域不能为空");
        }
        Long advanced = mapper.advanceRound(scope.name());
        if (advanced == null) {
            throw new IllegalStateException(
                    "轮次记录不存在：" + scope + "；迁移里应当已经写入这个作用域，缺了说明库没建好");
        }
        return advanced;
    }

    @Override
    public long currentRound(SchedulerRoundScope scope) {
        if (scope == null) {
            throw new IllegalArgumentException("轮转作用域不能为空");
        }
        Long current = mapper.currentRound(scope.name());
        if (current == null) {
            // 与 advanceRound 同一种语义：缺种子行说明迁移没跑完，不能把 0 当成「第一轮」混过去。
            throw new IllegalStateException(
                    "轮次记录不存在：" + scope + "；迁移里应当已经写入这个作用域，缺了说明库没建好");
        }
        return current;
    }
}
