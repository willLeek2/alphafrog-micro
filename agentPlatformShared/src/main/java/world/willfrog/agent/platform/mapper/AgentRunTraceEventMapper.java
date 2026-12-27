package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRunTraceEvent;

/**
 * 运行事件归档表 {@code alphafrog_agent_run_trace_event} 的写入 SQL 入口。
 *
 * <p>插入使用 {@code ON CONFLICT (run_id, seq) DO NOTHING}，由数据库唯一约束保留并发下
 * 第一条提交记录。本 Mapper 不加事务注解：归档 SQL 由调用方的 {@code NESTED} 保存点执行。</p>
 */
@Mapper
public interface AgentRunTraceEventMapper {

    /**
     * 幂等写入一行归档。冲突时忽略，不更新已有行。
     *
     * @return 实际插入行数；冲突为 0
     */
    int insertIgnore(AgentRunTraceEvent event);

    /**
     * 按运行编号与序号读回已有归档行；没有则返回空。
     */
    AgentRunTraceEvent findByRunIdAndSeq(@Param("runId") String runId, @Param("seq") int seq);
}
