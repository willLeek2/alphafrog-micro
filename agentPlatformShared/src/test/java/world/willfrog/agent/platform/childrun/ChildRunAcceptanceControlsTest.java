package world.willfrog.agent.platform.childrun;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChildRunAcceptanceControlsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void exactParentMemberIdentityBindsOnlyTheSpecifiedChild() throws Exception {
        var context = json.readTree("""
                {"childAcceptanceControls":[
                  {"for":{"planGeneration":2,"nodeId":"branch-a","nodeAttempt":1,
                          "segmentSequence":3,"modelTurn":4,"memberSeq":0,"toolCallId":"call-a"},
                   "acceptanceControlId":"control-a"},
                  {"for":{"planGeneration":2,"nodeId":"branch-a","nodeAttempt":1,
                          "segmentSequence":3,"modelTurn":4,"memberSeq":1,"toolCallId":"call-b"},
                   "acceptanceControlId":"control-b"}]}
                """);
        var first = identity(2, "branch-a", 1, 3, 4, 0, "call-a");

        assertThat(ChildRunAcceptanceControls.controlFor(context, first)).contains("control-a");
        assertThat(ChildRunAcceptanceControls.controlFor(context,
                identity(2, "branch-a", 1, 3, 4, 1, "call-b"))).contains("control-b");
        assertThat(ChildRunAcceptanceControls.controlFor(context,
                identity(2, "branch-a", 1, 3, 5, 0, "call-a"))).isEmpty();
        assertThat(ChildRunAcceptanceControls.controlFor(context,
                identity(2, "branch-a", 1, 4, 4, 0, "call-a"))).isEmpty();
        assertThat(ChildRunAcceptanceControls.controlFor(context,
                identity(3, "branch-a", 1, 3, 4, 0, "call-a"))).isEmpty();
        assertThat(ChildRunAcceptanceControls.controlFor(context,
                identity(2, "branch-b", 1, 3, 4, 0, "call-a"))).isEmpty();
    }

    @Test
    void overlappingOrReusedBindingsAreRejected() throws Exception {
        String one = """
                {"for":{"planGeneration":0,"nodeId":"n","nodeAttempt":0,
                        "segmentSequence":0,"modelTurn":0,"memberSeq":0,"toolCallId":"call-a"},
                 "acceptanceControlId":"control-a"}
                """.trim();
        assertThatThrownBy(() -> ChildRunAcceptanceControls.parse(
                json.readTree("{\"childAcceptanceControls\":[" + one + "," + one + "]}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重复绑定");
        String another = one.replace("memberSeq\":0", "memberSeq\":1")
                .replace("call-a", "call-b");
        assertThatThrownBy(() -> ChildRunAcceptanceControls.parse(
                json.readTree("{\"childAcceptanceControls\":[" + one + "," + another + "]}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("同一控制编号");
    }

    @Test
    void incompleteSelectorIsRejectedBeforeAnyChildRuns() throws Exception {
        var context = json.readTree("""
                {"childAcceptanceControls":[{"for":{"nodeId":"n","memberSeq":0},
                  "acceptanceControlId":"control-a"}]}
                """);
        assertThatThrownBy(() -> ChildRunAcceptanceControls.parse(context))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("字段必须恰好");
    }

    private static ChildRunAcceptanceControls.MemberIdentity identity(int plan, String node,
                                                                        int attempt, int segment,
                                                                        int turn, int sequence,
                                                                        String call) {
        return new ChildRunAcceptanceControls.MemberIdentity(plan, node, attempt, segment, turn,
                sequence, call);
    }

}
