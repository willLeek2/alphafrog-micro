package world.willfrog.agent.platform.wait;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;
import world.willfrog.agent.platform.workitem.SchedulerVersion;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 整组挂起请求对成员原始序号的校验。
 *
 * <p>只读工具内联改造把普通工具改成内联执行之后，同一批调用里只有异步工具写成等待成员，它们的原始序号
 * 会保留自己在整批调用里的位置，所以组内序号允许出现空洞；顺序与唯一性仍然要保证，恢复和配对
 * 都按这个顺序进行。</p>
 */
class WaitSuspensionRequestTest {

    private static final NodeWorkItemIdentity SEGMENT =
            new NodeWorkItemIdentity("run-stage3", 3, "todo_1", 0, 0);

    @Test
    void memberSequencesMayHaveGaps() {
        assertDoesNotThrow(() -> request(0, 2, 5));
    }

    @Test
    void memberSequencesMustStrictlyIncreaseInListOrder() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> request(0, 2, 1));
        assertTrue(error.getMessage().contains("严格递增"), error.getMessage());
    }

    @Test
    void duplicateMemberSequencesAreRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> request(0, 2, 2));
        assertTrue(error.getMessage().contains("严格递增"), error.getMessage());
    }

    @Test
    void aSingleMemberOrAnEmptyListIsHandledByItsOwnRule() {
        assertDoesNotThrow(() -> request(7));
        assertThrows(IllegalArgumentException.class, () -> request());
    }

    private static WaitSuspensionRequest request(int... memberSequences) {
        List<WaitMemberDraft> members = new ArrayList<>();
        for (int sequence : memberSequences) {
            members.add(new WaitMemberDraft(sequence, "call-" + sequence, "executePython", null));
        }
        return new WaitSuspensionRequest(
                SEGMENT,
                new NodeWorkItemVersions(0L, 0L, 1),
                "worker-1",
                0,
                SchedulerVersion.DUAL_POOL_V2,
                members,
                "{\"waitGroup\":{\"modelTurn\":0}}",
                "{\"kind\":\"TODO\"}");
    }
}
