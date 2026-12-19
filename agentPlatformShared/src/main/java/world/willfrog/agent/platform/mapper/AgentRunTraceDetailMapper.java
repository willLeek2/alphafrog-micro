package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRunTraceDetail;

import java.util.List;

/**
 * 运行轨迹长期明细表 {@code alphafrog_agent_run_trace_detail} 的 SQL 入口。
 *
 * <p>写入路径只使用 {@code ON CONFLICT (run_id, trace_id, content_type, chunk_no) DO NOTHING}：
 * 重复到达按分片忽略并视为成功，不更新已有行。查询索引 {@code (run_id, call_seq, id)} 支撑按运行顺序
 * 取回明细；清理路径按 {@code (expires_at, id)} 索引分批定位并删除到期行，只操作本表。</p>
 *
 * <p>调用方约束：批量写入与按主键集合删除都要求传入非空集合；空集合的展开会拼出非法 SQL，
 * 调用方必须先判空跳过。</p>
 */
@Mapper
public interface AgentRunTraceDetailMapper {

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
