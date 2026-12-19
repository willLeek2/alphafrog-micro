package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRunTraceDetail;

import java.util.List;

/**
 * 运行轨迹长期明细表 {@code alphafrog_agent_run_trace_detail} 的写入 SQL 入口。
 *
 * <p>写入路径先在写入事务开头设置仅当前事务有效的本地锁等待超时与语句超时
 * （{@link #setLocalLockTimeout()}），再在同一事务内获取按运行编号计算的事务级咨询锁
 * （{@link #acquireRunWriteLock(long)}），把同一运行的写入串行化；随后用
 * {@link #countByRunIdAndTraceId(String, String)} 判断该调用编号是否已有行：已有行时整笔按重复到达忽略，
 * 不再插入新内容类型或新分片；没有行时再用 {@link #countByRunIdAndCallSeq(String, long)} 核对调用序号是否已被
 * 同一运行的其它调用占用，未占用才调用 {@link #insertIgnoreBatch} 写入。写入语句使用
 * {@code ON CONFLICT (run_id, trace_id, content_type, chunk_no) DO NOTHING}，重复到达按分片忽略并视为成功，
 * 不更新已有行。</p>
 *
 * <p>调用方约束：批量写入要求传入非空集合；空集合的展开会拼出非法 SQL，调用方必须先判空跳过。
 * 读取与到期清理不使用本 Mapper 的语句，分别由下游读取实现与清理任务自己的 SQL 负责。</p>
 */
@Mapper
public interface AgentRunTraceDetailMapper {

    /**
     * 在当前写入事务开头设置本地锁等待超时（{@code lock_timeout} 为 5 秒）与语句超时
     * （{@code statement_timeout} 为 30 秒）。
     *
     * <p>{@code set_config} 第三个参数为 {@code true} 时配置只对当前事务有效，事务结束自动恢复；
     * 必须在任何可能等待锁的语句之前调用，避免并发写入同一运行编号时无限等待。</p>
     *
     * @return 固定返回 1（表示本地超时配置语句已执行）
     */
    int setLocalLockTimeout();

    /**
     * 在同一运行编号的写入事务内获取 PostgreSQL 事务级咨询锁，把同一运行的写入串行化。
     *
     * <p>锁键由调用方按运行编号计算成 64 位整数；锁在事务提交或回滚时自动释放。
     * SQL 用 {@code SELECT 1} 包一层，是因为 {@code pg_advisory_xact_lock} 返回 void，
     * MyBatis 不能直接把它当成整数读取。锁等待时间受同一事务开头的
     * {@link #setLocalLockTimeout()} 约束。</p>
     *
     * @param lockKey 按运行编号计算的 64 位锁键
     * @return 固定返回 1（拿锁成功才会返回；拿不到锁会等待到事务结束或超时）
     */
    int acquireRunWriteLock(@Param("lockKey") long lockKey);

    /**
     * 统计同一运行内某个调用编号已有的行数，用于判断该调用是否已到达过。
     *
     * <p>查询条件 {@code (run_id, trace_id)} 命中唯一约束最左前缀，重复到达时整笔写入按重复忽略。</p>
     *
     * @return 已有的行数；0 表示该调用编号尚未写入
     */
    int countByRunIdAndTraceId(@Param("runId") String runId,
                               @Param("traceId") String traceId);

    /**
     * 批量幂等写入，供一次逻辑调用的所有内容与所有分片在同一事务内提交。
     *
     * @param items 非空明细列表；空列表不得调用
     * @return 实际插入行数；重复分片不计入
     */
    int insertIgnoreBatch(@Param("items") List<AgentRunTraceDetail> items);

    /**
     * 统计同一运行内某个调用序号已被占用的行数；写入前在事务内核对是否重号。
     */
    int countByRunIdAndCallSeq(@Param("runId") String runId,
                               @Param("callSeq") long callSeq);
}
