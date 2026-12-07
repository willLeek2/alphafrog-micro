package world.willfrog.agentlangchain.execution;

import world.willfrog.agent.platform.dataanalysis.PythonRepairContext;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

import java.util.Map;

/**
 * 恢复分段开始前对 Python 代码修复回合的判定。
 *
 * <p>第二版没有第一版那种挂在锚点上的修复状态，判定只从同一次节点尝试的异步任务行派生：
 * 失败行上的结束分类、可重试标记与修复标记决定这次恢复是继续修复、次数用尽，还是按普通失败收尾。
 * 判定结果只对当前分段有效，不写成新的持久状态。</p>
 *
 * <p>四种结果对应三个去向：{@link None} 正常把成员结果交回模型；{@link Repair} 在模型回合前追加
 * 修复说明并装上失败指纹集合；{@link Exhausted} 与 {@link TerminalFailure} 直接让节点失败，
 * 不再给模型新的回合。</p>
 */
public sealed interface PythonRepairRound {

    /**
     * 不进入修复回合。
     *
     * <p>{@code context} 为空表示这次恢复没有可用的失败指纹；非空时仍要把指纹装进线程上下文，
     * 拦住「换一个工具调用标识原样重放已失败代码」的请求。</p>
     */
    record None(PythonRepairContext context) implements PythonRepairRound {
    }

    /**
     * 进入第 {@code attempt} 次修复回合。
     *
     * @param roundStart    这一分段是否正是这一轮修复的开始（最新一条真实派发的任务行就是那次可修复失败）。
     *                      修复回合里模型被原地拒绝（例如原样重放被拦下）后，控制权会经过一个只有失败结果
     *                      的分段再回到模型；那一分段仍属同一轮修复，但不重复追加说明、也不重复发修复事件。
     * @param instruction   追加在成员结果之后的修复说明；只有轮次开始的那一段才需要
     * @param context       失败指纹集合与尝试次数，派发工具前装进线程上下文
     * @param eventMetadata 节点修复事件的元数据（尝试次数、失败请求条数、结束分类）
     */
    record Repair(int attempt,
                  boolean roundStart,
                  PromptText instruction,
                  PythonRepairContext context,
                  Map<String, Object> eventMetadata) implements PythonRepairRound {
    }

    /**
     * 可修复失败已经达到上限，节点按 {@code reasonCode} 失败。
     *
     * @param failureMetadata 节点失败事件的元数据（是否用尽、上限、失败请求条数、停在第几次修复）
     */
    record Exhausted(String reasonCode,
                     Map<String, Object> failureMetadata,
                     PythonRepairContext context) implements PythonRepairRound {
    }

    /** 最新一条失败不是可修复失败（基础设施故障、可重试失败、结果过大等），节点按普通失败收尾。 */
    record TerminalFailure(String reasonCode, PythonRepairContext context) implements PythonRepairRound {
    }

    /** 没有修复判定时的空结果；测试与不接任务存储的调用点用它。 */
    static None none(PythonRepairContext context) {
        return new None(context);
    }
}
