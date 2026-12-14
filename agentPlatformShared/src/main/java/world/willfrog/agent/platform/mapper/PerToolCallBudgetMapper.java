package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface PerToolCallBudgetMapper {

    int ensureRow(@Param("rootRunId") String rootRunId,
                  @Param("turnGeneration") int turnGeneration,
                  @Param("toolName") String toolName);

    int insertOperation(@Param("operationId") String operationId,
                        @Param("rootRunId") String rootRunId,
                        @Param("turnGeneration") int turnGeneration,
                        @Param("toolName") String toolName);

    int tryIncrement(@Param("rootRunId") String rootRunId,
                     @Param("turnGeneration") int turnGeneration,
                     @Param("toolName") String toolName,
                     @Param("limit") int limit);

    int decrement(@Param("rootRunId") String rootRunId,
                  @Param("turnGeneration") int turnGeneration,
                  @Param("toolName") String toolName);

    int deleteOperation(@Param("operationId") String operationId);

    Integer usedCount(@Param("rootRunId") String rootRunId,
                      @Param("turnGeneration") int turnGeneration,
                      @Param("toolName") String toolName);

    String findOperation(@Param("operationId") String operationId);
}
