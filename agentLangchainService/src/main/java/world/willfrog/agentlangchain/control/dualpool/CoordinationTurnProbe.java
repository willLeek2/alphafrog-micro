package world.willfrog.agentlangchain.control.dualpool;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 协调回合的进出计时：只服务观测，不参与调度判断。
 *
 * <p>协调入口的应用侧读数要求「协调入口同一时刻只占一条连接」有应用侧读数。数据库侧的连接数与锁等待
 * 只能说明整个进程，分不出协调入口；这里在分发器真正调用协调处理的入口前后各取一次时钟，
 * 记下回合数、总耗时、最大耗时与最近一次耗时，随 {@code /agent-langchain/scheduler} 输出。
 * 读数不加锁、不查库，抓取本身不影响被观测的调度。</p>
 */
@Component
public class CoordinationTurnProbe {

    private final LongAdder turns = new LongAdder();
    private final LongAdder totalNanos = new LongAdder();
    private final AtomicLong maxNanos = new AtomicLong();
    private final AtomicLong lastNanos = new AtomicLong();

    /** 记一次协调回合的耗时；负值视为无效输入，直接忽略。 */
    public void record(long durationNanos) {
        if (durationNanos < 0) {
            return;
        }
        turns.increment();
        totalNanos.add(durationNanos);
        lastNanos.set(durationNanos);
        maxNanos.accumulateAndGet(durationNanos, Math::max);
    }

    /** 当前读数的快照；单位是毫秒，回合数为零时平均值也报零。 */
    public Map<String, Object> snapshot() {
        long count = turns.sum();
        long total = totalNanos.sum();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("turns", count);
        body.put("totalMs", total / 1_000_000.0);
        body.put("maxMs", maxNanos.get() / 1_000_000.0);
        body.put("lastMs", lastNanos.get() / 1_000_000.0);
        body.put("avgMs", count == 0 ? 0.0 : total / 1_000_000.0 / count);
        return body;
    }
}
