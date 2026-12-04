package world.willfrog.agentlangchain.control.dualpool;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;

/**
 * 运行期读到无法归属到存活运行的记录时，把所属运行标成失败并把它名下的未完成分段移出可领取集合。
 *
 * <p>只处理「所属运行读得回来、非终态，但恢复事实自相矛盾」这一类：运行协调或租约接管已经确认
 * 没有别的进程在服务这条 Run，它自己又永远走不到可恢复的状态，再留着只会被每一轮扫描反复读到。
 * 处理分两步：先按读到的原状态把运行原子写成 FAILED 并留原因码；成功后再取消它名下所有未完成
 * 分段（工作项进入 CANCELED，带同一个原因码），这些分段从此不再出现在可领取扫描里。</p>
 *
 * <p>两步都不重试：状态在读取之后被控制面改过（影响 0 行）就什么都不做，控制面的结果优先；
 * 取消分段逐条按各自的行身份与版本做条件更新，别人的更新优先。运行已终态却仍在途的记录不归这里，
 * 由运行协调每轮的 {@code sweepTerminalResidue} 与读状态时的 {@code closeIfTerminal} 收口。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BadRecordRunSettler {

    private final AgentRunMapper runMapper;
    private final NodeWorkItemStore workItemStore;

    /**
     * 把所属运行标失败并取消它名下未完成的分段。
     *
     * @param run        调用方刚读到的运行（原状态参与条件更新）
     * @param reasonCode 写进 {@code last_error} 与分段取消原因的原因码
     * @return true 表示运行确实被这一次调用标成了失败；false 表示状态已经变了或参数不完整，不做任何改动
     */
    public boolean failRunAndCloseRecords(AgentRun run, String reasonCode) {
        if (run == null || run.getId() == null || run.getUserId() == null
                || run.getStatus() == null || reasonCode == null || reasonCode.isBlank()) {
            return false;
        }
        int failed = runMapper.failBadRecordRun(
                run.getId(), run.getUserId(), run.getStatus(), reasonCode);
        if (failed != 1) {
            log.warn("坏记录所属运行的状态已经变化，本次不标失败: runId={} status={} reason={}",
                    run.getId(), run.getStatus(), reasonCode);
            return false;
        }
        int closed = 0;
        var items = workItemStore.listUnfinishedByRun(run.getId());
        for (NodeWorkItem item : items) {
            NodeWorkItemMutationResult canceled = workItemStore.cancel(
                    item.identity(), value(item.getRunControlVersion()),
                    value(item.getClaimEpoch()), reasonCode);
            if (canceled.applied()) {
                closed++;
            }
        }
        log.error("运行协调读到无法归属到存活运行的记录，已把所属运行标为失败: runId={} reason={} "
                        + "未完成分段={} 已取消={}",
                run.getId(), reasonCode, items.size(), closed);
        return true;
    }

    private static long value(Long raw) {
        return raw == null ? 0L : raw;
    }

    private static int value(Integer raw) {
        return raw == null ? 0 : raw;
    }
}
