package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentRunEvent;

import java.util.List;

@Mapper
public interface AgentRunEventMapper {

    int insert(AgentRunEvent event);

    int insertOnce(AgentRunEvent event);

    AgentRunEvent findByRunIdAndDedupeKey(@Param("runId") String runId,
                                          @Param("dedupeKey") String dedupeKey);

    List<AgentRunEvent> listByRunIdAfterSeq(@Param("runId") String runId,
                                           @Param("afterSeq") int afterSeq,
                                           @Param("limit") int limit);

    Integer findMaxSeq(@Param("runId") String runId);

    AgentRunEvent findLatestByRunId(@Param("runId") String runId);

    /**
     * 按（Run，序号）读回那一条事件；没有就返回空。
     *
     * <p>写进去之后要拿库里的那一行当投射来源：插入不写 {@code created_at}（用库自己的当前时间），
     * 负载又存成 jsonb，读回来的文本与 Java 对象里的字符串不保证一样。事件流的成员里带着这两样，
     * 按 Java 对象投一次、按库里的行再投一次，同一个事件就会变成两个成员。</p>
     */
    AgentRunEvent findByRunIdAndSeq(@Param("runId") String runId, @Param("seq") int seq);

    /** 某个 Run 上第一条指定类型的事件；没有就返回空。接收事实只有一条，按它补投。 */
    AgentRunEvent findFirstByRunIdAndType(@Param("runId") String runId,
                                          @Param("eventType") String eventType);

    List<AgentRunEvent> listLatestByRunId(@Param("runId") String runId,
                                          @Param("limit") int limit);

    List<AgentRunEvent> listByRunId(@Param("runId") String runId);

    List<String> listRunIdsWithExecutePythonArtifacts(@Param("runIds") List<String> runIds);

    /** 按运行与事件类型读取事件（按序号升序）。 */
    List<AgentRunEvent> listByRunIdAndType(@Param("runId") String runId,
                                           @Param("eventType") String eventType);

    /** 根树范围内某类事件的计数：根运行与子运行意图表里 root_run_id 相同的子运行。 */
    int countEventsByTypeForRootTree(@Param("rootRunId") String rootRunId,
                                     @Param("eventType") String eventType);

    /**
     * 根树范围内工具调用失败次数：事件类型为 {@code TOOL_CALL_FINISHED} 且负载里
     * {@code success=false} 的行数，范围同样是根运行及其子运行。
     */
    int countToolFailuresByRunIds(@Param("rootRunId") String rootRunId);
}
