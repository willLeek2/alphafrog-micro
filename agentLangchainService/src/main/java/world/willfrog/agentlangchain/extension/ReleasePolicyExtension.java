package world.willfrog.agentlangchain.extension;

import world.willfrog.agent.platform.entity.AgentRun;

import java.util.Optional;

/**
 * 结果放行策略的扩展点。
 *
 * <p>生产源码只依赖这个接口。默认实现对所有 Run 都返回空：没有策略，成员照原来的方式立刻收尾。
 * 验收构建里的实现按 Run 取预置数据里的策略，返回一个会话句柄；同一个 Run 每次取到的是同一个会话，
 * 压住计时这类进程内状态才不会每一轮清零。Run 走到终态时清理会话，并在这里写下这次验收的核对结论。</p>
 */
public interface ReleasePolicyExtension {

    /**
     * 取一条 Run 的放行策略会话。
     *
     * @param run 正在执行的 Run
     * @return 没有策略时为 {@link Optional#empty()}
     * @throws ReleasePolicyUnavailableException 带了预置数据编号但策略现在读不出来、内容被改过
     */
    Optional<RunReleasePolicy> forRun(AgentRun run);

    /**
     * Run 走到终态：放掉这条 Run 的会话与进程内状态。
     *
     * <p>默认实现什么都不做。验收实现顺手把这次验收的核对结论落进库里，所以订阅终态事件的生产
     * 监听器只转给这里，不关心结论怎么算。</p>
     *
     * @param runId 走到终态的 Run
     */
    default void onRunFinalized(String runId) {
    }

    /** 忘记一条成员的压住计时；默认实现没有策略，什么都不用放掉。 */
    default void forgetMember(String runId, long groupId, String memberIdentity) {
    }

    /** 当前进程里被压住的成员条数；默认实现没有策略，恒为 0。 */
    default int heldMemberCount() {
        return 0;
    }

    /** 什么都不接管的默认实现。 */
    ReleasePolicyExtension NONE = run -> Optional.empty();
}
