package world.willfrog.agentlangchain.acceptance;

import dev.langchain4j.model.chat.ChatModel;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agentlangchain.extension.ModelCallIdentity;
import world.willfrog.agentlangchain.extension.StageModelExtension;
import world.willfrog.agentlangchain.extension.StageModelSelection;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 验收构建里的阶段模型扩展：带预置数据编号的 Run 三个阶段共用同一个脚本模型。
 *
 * <p>脚本没点名的调用才按阶段去取真实模型：规划走规划客户端，节点与图判定走执行客户端，
 * 写答案走写答案客户端。真实模型由调用方以「要用的时候再算」的形式传进来，纯预录的 Run
 * 不会提前解析供应商、也不会碰密钥。</p>
 *
 * <p>规划端点的名字写成预置数据标记：事件与归档证明里一眼看得出这条 Run 带了预录名单。
 * 未声明调用真正打到哪一家供应商，记在那一次真实模型调用自己的事件里。</p>
 */
@Component
public class AcceptanceStageModelExtension implements StageModelExtension {

    private final AcceptanceFixtureModelRegistry fixtureModels;

    public AcceptanceStageModelExtension(AcceptanceFixtureModelRegistry fixtureModels) {
        this.fixtureModels = fixtureModels;
    }

    @Override
    public Optional<StageModelSelection> stageModelsFor(AgentRun run,
                                                       Supplier<StageModelSelection> ordinaryModels) {
        Optional<AcceptanceFixtureModelRegistry.ScriptedStage> scripted = fixtureModels.stageForRun(run);
        if (scripted.isEmpty()) {
            return Optional.empty();
        }
        AcceptanceFixtureModelRegistry.ScriptedStage stage = scripted.get();
        ChatModel scriptedModel = stage.model().withRealModel(identity -> {
            StageModelSelection ordinary = ordinaryModels.get();
            return switch (identity.stage()) {
                case PLANNING -> ordinary.planningModel();
                case ANSWER -> ordinary.finalAnswerModel();
                case NODE, JUDGE -> ordinary.executionModel();
            };
        });
        String endpointName = AcceptanceFixtureModelRegistry.ScriptedStage.ENDPOINT_NAME;
        return Optional.of(new StageModelSelection(
                scriptedModel,
                scriptedModel,
                scriptedModel,
                endpointName,
                stage.modelName(),
                List.of(),
                endpointName,
                endpointName));
    }

    @Override
    public ChatModel bindCall(ChatModel defaultModel, Supplier<ModelCallIdentity> call) {
        if (!(defaultModel instanceof ScriptedChatModel scripted)) {
            return defaultModel;
        }
        return scripted.boundTo(toFixtureIdentity(call.get()));
    }

    /** 中立身份与验收自己的身份只差一个同名枚举，转换放在这里，生产源码不必认识任何一边。 */
    static FixtureCallIdentity toFixtureIdentity(ModelCallIdentity identity) {
        return new FixtureCallIdentity(identity.runId(),
                FixtureCallIdentity.Stage.valueOf(identity.stage().name()),
                identity.scope());
    }
}
