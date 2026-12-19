package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRunTraceDetail;

import java.util.List;

/**
 * 运行轨迹长期明细表 {@code alphafrog_agent_run_trace_detail} 的 SQL 入口。
 *
 * <p>写入路径先在同一数据库事务内获取按运行编号计算的事务级咨询锁
 * （{@link #acquireRunWriteLock(long)}），把同一运行的写入串行化，再用
 * {@link #countByRunIdAndTraceId(String, String)} 判断该调用编号是否已有行：已有行时整笔按重复到达忽略，
 * 不再插入新内容类型或新分片；没有行时才核对调用序号并调用 {@link #insertIgnoreBatch}，写入语句使用
 * {@code ON CONFLICT (run_id, trace_id, content_type, chunk_no) DO NOTHING}，重复到达按分片忽略并视为成功，
 * 不更新已有行。查询索引 {@code (run_id, call_seq, id)} 支撑按运行顺序取回明细；清理路径按
 * {@code (expires_at, id)} 索引分批定位并删除到期行，只操作本表。</p>
 *
 * <p>调用方约束：批量写入与按主键集合删除都要求传入非空集合；空集合的展开会拼出非法 SQL，
 * 调用方必须先判空跳过。</p>
 */
@Mapper
public interface AgentRunTraceDetailMapper {

    /**
     * 在同一运行编号的写入事务内获取 PostgreSQL 事务级咨询锁，把同一运行的写入串行化。
     *
     * <p>锁键由调用方按运行编号计算成 64 位整数；锁在事务提交或回滚时自动释放。
     * SQL 用 {@code SELECT 1} 包一层，是因为 {@code pg_advisory_xact_lock} 返回 void，
     * MyBatis 不能直接把它当成整数读取。</p>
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
     * 单条幂等写入。
     *
     * @return 实际插入行数：新行返回 1，命中唯一约束返回 0
     */
    int insertIgnore(AgentRunTraceDetail detail);

    /**
     * 批量幂等写入，供一次逻辑调用的所有内容与所有分片在同一事务内提交。
     *
     * @param items 非空明细列表；空列表不得调用
     * @return 实际插入行数；重复分片不计入
     */
    int insertIgnoreBatch(@Param("items") List<AgentRunTraceDetail> items);

    /**
     * 按运行取回全部明细，按 {@code (call_seq, id)} 升序。
     *
     * <p>同一调用序号下不同内容类型与分片靠主键 {@code id} 兜底，不丢内容。</p>
     */
    List<AgentRunTraceDetail> listByRunId(@Param("runId") String runId);

    /**
     * 按运行游标分页取回明细，按 {@code (call_seq, id)} 升序。
     *
     * @param afterCallSeq 上一页最后一条的 {@code call_seq}
     * @param afterId      上一页最后一条的 {@code id}
     * @param limit        本页最多返回条数
     */
    List<AgentRunTraceDetail> listByRunIdAfter(@Param("runId") String runId,
                                               @Param("afterCallSeq") long afterCallSeq,
                                               @Param("afterId") long afterId,
                                               @Param("limit") int limit);

    /**
     * 统计同一运行内某个调用序号已被占用的行数；退路序号写入前核对是否重号。
     */
    int countByRunIdAndCallSeq(@Param("runId") String runId,
                               @Param("callSeq") long callSeq);

    /**
     * 按 {@code (expires_at, id)} 索引取一批已到期行的主键。
     *
     * @param limit 本批最多返回条数
     */
    List<Long> listDueIds(@Param("limit") int limit);

    /**
     * 按主键集合删除；空集合不得调用。
     *
     * @return 实际删除行数
     */
    int deleteByIds(@Param("ids") List<Long> ids);

    /**
     * 按 {@code (expires_at, id)} 索引定位并删除一批已到期行，供清理任务在单条短事务里调用。
     *
     * @param limit 本批最多删除行数
     * @return 实际删除行数
     */
    int deleteDueBatch(@Param("limit") int limit);

    /**
     * 统计当前已到期（{@code expires_at < CURRENT_TIMESTAMP}）的剩余行数。
     */
    long countDue();
}
