package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCostArchive;

/**
 * 模型调用成本归档表 {@code alphafrog_agent_run_llm_call_cost_archive} 的插入与查询入口。
 *
 * <p>只提供插入和查询，不提供 UPDATE / DELETE。到期清理任务用独立 SQL 做批量归档，
 * 本 Mapper 供内部核对读取。</p>
 */
@Mapper
public interface AgentRunLlmCallCostArchiveMapper {

    /**
     * 插入一行归档记录，保留原 {@code id} 与 {@code recordId}。
     * {@code record_id} 冲突时跳过已有行。
     *
     * @return 实际插入行数；冲突跳过时为 0
     */
    int insertIgnore(AgentRunLlmCallCostArchive row);

    /** 按业务编号读取归档行；没有则返回 null。 */
    AgentRunLlmCallCostArchive selectByRecordId(@Param("recordId") String recordId);
}
