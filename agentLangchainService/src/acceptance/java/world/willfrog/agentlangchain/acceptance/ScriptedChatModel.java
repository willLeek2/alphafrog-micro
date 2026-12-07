package world.willfrog.agentlangchain.acceptance;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import static world.willfrog.agentlangchain.acceptance.AcceptanceFixtureExecutionException.refuse;

/**
 * 按预置数据脚本作答的模型。
 *
 * <p>它不按「第几次调用」发回合，而是按调用身份发：每种调用各自带上自己的身份（
 * {@link FixtureCallIdentity}），{@link FixtureCallStore} 找出声明回答这一次调用的回合、原子认领。
 * 所以同一个模型实例可以同时服务同一条 Run 上并行的几个节点，谁都不会拿错——拿哪一份只由身份决定，
 * 与调用先后无关。</p>
 *
 * <p>身份要显式绑上来：这个类本身是「模板」，{@link #boundTo(FixtureCallIdentity)} 返回的才是一次
 * 具体调用用的模型。没绑身份就被调用时当场拒绝（错误码 {@code acceptance_fixture_call_identity_missing}）：
 * 认不出这是哪一次调用，就没法知道该给哪一份回复，随便给一份等于让一次本该失败的验收看起来跑过去了。</p>
 *
 * <p>落点选在 {@code doChat}：仓库里调用模型的方式不止一种（规划回合走 {@code chat(List)}、
 * 节点回合走 {@code chat(ChatRequest)}、DAG 判定直接调 {@code doChat}、LC4j 的 AiServices
 * 内部也落在 {@code doChat}）。langchain4j 的这几个入口最终都会走到 {@code doChat}，
 * 写在这一层就全覆盖了；写在上层会漏掉直接调 {@code doChat} 的那条路。</p>
 *
 * <p>脚本 {@code for} 点名的回合发预录。没点名的调用，若绑了该阶段真实模型，就把请求交给它；
 * 真实模型按第一次未声明调用再去建，纯预录 Run 碰不到供应商配置。声明匹配但回合都被领走、
 * 身份认不出、预置数据中途换了，仍当场拒绝。</p>
 */
public class ScriptedChatModel implements ChatModel {

    /**
     * 这一段模型调用开始时重读回来的预置数据内容。
     *
     * <p>同一个阶段模型对象会承担这条 Run 上的多次模型调用（节点分段重做、挂起后接着跑、
     * 进程重启后重领）。每次都按「现在库里那一版」重读一次：建对象那一刻读到的内容只是当时的
     * 事实，拿它当以后每一次调用的事实，会在预置数据行被原位改过之后继续按旧内容作答，而库里记的
     * 摘要已经换成新的。</p>
     *
     * @param fixtureId 重读到的预置数据编号
     * @param scenarioId 重读到的场景编号
     * @param script    重读并解析出来的脚本
     */
    public record FixtureScript(String fixtureId, String scenarioId, FrozenModelScript script) {
    }

    private final String runId;
    private final String fixtureId;
    private final String scenarioId;
    private final FrozenModelScript script;
    private final FixtureCallStore callStore;
    private final Supplier<FixtureScript> currentFixture;
    private final Function<FixtureCallIdentity, ChatModel> realModelFor;

    public ScriptedChatModel(String runId,
                             String fixtureId,
                             String scenarioId,
                             FrozenModelScript script,
                             FixtureCallStore callStore,
                             Supplier<FixtureScript> currentFixture) {
        this(runId, fixtureId, scenarioId, script, callStore, currentFixture, null);
    }

    public ScriptedChatModel(String runId,
                             String fixtureId,
                             String scenarioId,
                             FrozenModelScript script,
                             FixtureCallStore callStore,
                             Supplier<FixtureScript> currentFixture,
                             Function<FixtureCallIdentity, ChatModel> realModelFor) {
        this.runId = runId;
        this.fixtureId = fixtureId;
        this.scenarioId = scenarioId;
        this.script = script;
        this.callStore = callStore;
        this.currentFixture = currentFixture;
        this.realModelFor = realModelFor;
    }

    /**
     * 给这份模板补上「未声明调用走哪一个真实模型」。三个阶段可以共用同一个实例：按调用身份的阶段
     * 去取规划、执行或写答案那一个客户端。供应商客户端在第一次未声明调用时才建。
     */
    public ScriptedChatModel withRealModel(Function<FixtureCallIdentity, ChatModel> realModelFor) {
        return new ScriptedChatModel(runId, fixtureId, scenarioId, script, callStore, currentFixture, realModelFor);
    }

    /** 模板自己不能被调用：调用方拿到模型后必须先用 {@link #boundTo(FixtureCallIdentity)} 绑上身份。 */
    @Override
    public ChatResponse doChat(ChatRequest chatRequest) {
        throw refuse("acceptance_fixture_call_identity_missing",
                "预置数据 " + fixtureId + "（场景 " + scenarioId + "）的模型被调用时没有带调用身份："
                        + "脚本按调用身份发回复，认不出这是哪一次调用就不能作答");
    }

    /**
     * 绑定一次调用：返回的模型只服务这一个身份。
     *
     * <p>同一个身份重复调用（重试、挂起后重做、进程重启后重领）拿到同一个回合；不同身份各自领
     * 自己声明的那一份。</p>
     */
    public ChatModel boundTo(FixtureCallIdentity identity) {
        if (identity == null) {
            throw refuse("acceptance_fixture_call_identity_missing",
                    "预置数据 " + fixtureId + "（场景 " + scenarioId + "）的调用身份是空的");
        }
        if (!runId.equals(identity.runId())) {
            throw refuse("acceptance_fixture_call_identity_missing",
                    "预置数据 " + fixtureId + " 绑的是 Run " + runId + "，调用身份写的是 " + identity.runId()
                            + "：模型只能服务自己那条 Run");
        }
        return new Bound(this, identity);
    }

    /** 脚本总回合数。 */
    public int scriptSize() {
        return script.size();
    }

    /** 这条 Run 用的是哪一条预置数据的哪一个场景：事件与日志里直接看得出来。 */
    public String describe() {
        return "acceptance-fixture:" + fixtureId + "/" + scenarioId;
    }

    public String fixtureId() {
        return fixtureId;
    }

    public String scenarioId() {
        return scenarioId;
    }

    /** 这份脚本的摘要：认领行里记的、以及验收证据里的都是它。 */
    public String scriptDigest() {
        return script.digest();
    }

    /** 正在跑的那条 Run。 */
    public String runId() {
        return runId;
    }

    /**
     * 这一次调用用哪一个回合作答。
     *
     * <p>先用现在这一版预置数据内容认领：预置数据行被原位改过时，认领那一步拿冻结的摘要一比就拒掉，
     * 不会照着新内容作答、也不会把旧内容当成现在的事实。拿回来的回合再从这一次读到的脚本里取。
     * </p>
     */
    private AiMessage answerFor(FixtureCallIdentity identity) {
        FixtureScript current = currentFixture.get();
        if (!fixtureId.equals(current.fixtureId()) || !scenarioId.equals(current.scenarioId())) {
            throw refuse("acceptance_fixture_identity_changed",
                    "这条 Run 一开始用的是预置数据 " + fixtureId + "/" + scenarioId + "，现在读到的是 "
                            + current.fixtureId() + "/" + current.scenarioId()
                            + "：同一条 Run 的预置数据身份不许中途换");
        }
        FixtureCallStore.Claim claim = callStore.claim(runId, fixtureId, scenarioId,
                current.script(), identity);
        return messageOf(current.script().turns().get(claim.turnIndex()));
    }

    private static AiMessage messageOf(FrozenModelScript.Turn turn) {
        if (turn.toolCalls().isEmpty()) {
            return AiMessage.from(turn.text());
        }
        List<ToolExecutionRequest> requests = new ArrayList<>();
        for (FrozenModelScript.ToolCall call : turn.toolCalls()) {
            requests.add(ToolExecutionRequest.builder()
                    .id(call.id())
                    .name(call.name())
                    .arguments(call.argumentsJson())
                    .build());
        }
        return AiMessage.builder()
                .text(turn.text())
                .toolExecutionRequests(requests)
                .build();
    }

    /** 一次具体调用用的模型：身份固定，其余都交给模板。 */
    private record Bound(ScriptedChatModel template, FixtureCallIdentity identity) implements ChatModel {

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            try {
                return ChatResponse.builder().aiMessage(template.answerFor(identity)).build();
            } catch (AcceptanceFixtureExecutionException error) {
                if (!"acceptance_fixture_no_declared_turn".equals(error.code())
                        || template.realModelFor == null) {
                    throw error;
                }
                ChatModel real = template.realModelFor.apply(identity);
                if (real == null) {
                    throw error;
                }
                return real.doChat(chatRequest);
            }
        }
    }
}
