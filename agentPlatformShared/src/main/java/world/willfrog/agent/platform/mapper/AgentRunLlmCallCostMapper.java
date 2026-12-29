package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCost;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCostTreeAggregate;

/**
 * 模型调用成本表 {@code alphafrog_agent_run_llm_call_cost} 的插入与查询入口。
 *
 * <p>只提供插入和查询，不提供 UPDATE / DELETE。到期清理由清理任务自己的 SQL 负责。</p>
 */
@Mapper
public interface AgentRunLlmCallCostMapper {

    /**
     * 插入一行成本明细。调用方需先生成 {@code recordId}。
     *
     * @return 实际插入行数
     */
    int insert(AgentRunLlmCallCost row);

    /** 按运行编号与调用编号读取已有行；没有则返回 null。 */
    AgentRunLlmCallCost selectByRunIdAndTraceId(@Param("runId") String runId,
                                                @Param("traceId") String traceId);

    /** 按业务编号读取一行；没有则返回 null。 */
    AgentRunLlmCallCost selectByRecordId(@Param("recordId") String recordId);

    /**
     * 根运行范围（根运行及其子运行）的模型调用记录行数，即逻辑调用轮数。
     * 包含失败调用与异常计费行；没有记录时返回 0。
     */
    long countByRunTree(@Param("rootRunId") String rootRunId);

    /**
     * 根运行范围（根运行及其子运行）的模型调用成本与词元聚合。
     * 没有记录时各列返回 0，调用方结合 {@code turns} 判断是否有数据。
     */
    AgentRunLlmCallCostTreeAggregate sumCostByRunTree(@Param("rootRunId") String rootRunId);
}
