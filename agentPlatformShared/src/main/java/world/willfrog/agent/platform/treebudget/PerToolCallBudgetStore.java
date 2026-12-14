package world.willfrog.agent.platform.treebudget;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.agent.platform.mapper.PerToolCallBudgetMapper;

/**
 * 按（根运行编号、提问轮次、工具名）统计真正执行成功的调用次数。
 * 限流或重复拦截未执行时调用 {@link #release} 退回额度。
 */
@Repository
@RequiredArgsConstructor
public class PerToolCallBudgetStore {

    public enum Decision {
        CONFIRMED,
        ALREADY_COUNTED,
        EXCEEDED
    }

    private final PerToolCallBudgetMapper mapper;

    @Transactional
    public Decision tryConsume(String rootRunId, int turnGeneration, String toolName, String operationId, int limit) {
        if (rootRunId == null || toolName == null || operationId == null || limit <= 0) {
            return Decision.EXCEEDED;
        }
        mapper.ensureRow(rootRunId, turnGeneration, toolName);
        if (mapper.findOperation(operationId) != null) {
            return Decision.ALREADY_COUNTED;
        }
        if (mapper.insertOperation(operationId, rootRunId, turnGeneration, toolName) != 1) {
            return Decision.ALREADY_COUNTED;
        }
        if (mapper.tryIncrement(rootRunId, turnGeneration, toolName, limit) == 1) {
            return Decision.CONFIRMED;
        }
        mapper.deleteOperation(operationId);
        return Decision.EXCEEDED;
    }

    @Transactional
    public void release(String rootRunId, int turnGeneration, String toolName, String operationId) {
        if (operationId == null || mapper.findOperation(operationId) == null) {
            return;
        }
        mapper.deleteOperation(operationId);
        mapper.decrement(rootRunId, turnGeneration, toolName);
    }

    public int usedCount(String rootRunId, int turnGeneration, String toolName) {
        Integer used = mapper.usedCount(rootRunId, turnGeneration, toolName);
        return used == null ? 0 : used;
    }
}
