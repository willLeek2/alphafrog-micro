package world.willfrog.agentlangchain.extension;

import dev.langchain4j.model.chat.ChatModel;
import world.willfrog.agent.platform.entity.AgentRun;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 阶段模型的扩展点：让验收构建接管某条 Run 的三阶段模型，并且把每一次调用绑定到它的调用身份上。
 *
 * <p>生产源码只依赖这个接口，不依赖任何验收类。默认实现在两个方法上都不做任何事：阶段模型的挑选
 * 返回空，调用绑定原样返回调用方给的默认模型。所以普通请求走的是原来那条「按配置解析真实模型」的路，
 * 一分钱额外开销都没有。</p>
 *
 * <p>验收构建里的实现只在带夹具编号的 Run 上接管：三个阶段共用同一个脚本模型；脚本没点名的调用才
 * 按阶段去取真实模型，真实模型由调用方以「要用的时候再算」的形式传进来，纯预录的 Run 因此不会提前
 * 解析供应商、也不会碰密钥。</p>
 */
public interface StageModelExtension {

    /**
     * 为一条 Run 选阶段模型。
     *
     * @param run            正在执行的 Run
     * @param ordinaryModels 普通模型的取法；只有实现真的需要真实模型兜底时才调用它，调用次数不限
     * @return 空表示这条 Run 不归扩展管，调用方按原路径解析
     */
    Optional<StageModelSelection> stageModelsFor(AgentRun run, Supplier<StageModelSelection> ordinaryModels);

    /**
     * 把一次模型调用绑定到它的身份上。
     *
     * <p>身份用「要用的时候再算」的形式传：普通 Run 上算身份这件事根本不该发生，为了一个用不上的值
     * 去拼身份只会在字段不齐的调用点上平白报错。默认实现不调用这个取值函数，直接返回默认模型。</p>
     *
     * @param defaultModel 调用点原本要用的模型
     * @param call         这一次调用的身份
     * @return 这一次调用实际使用的模型；默认就是 {@code defaultModel}
     */
    default ChatModel bindCall(ChatModel defaultModel, Supplier<ModelCallIdentity> call) {
        return defaultModel;
    }

    /** 已经算好身份的写法；默认实现转给上面那个延迟取值的版本。 */
    default ChatModel bindCall(ChatModel defaultModel, ModelCallIdentity call) {
        return bindCall(defaultModel, () -> call);
    }

    /** 什么都不接管的默认实现。 */
    StageModelExtension NONE = (run, ordinaryModels) -> Optional.empty();
}
