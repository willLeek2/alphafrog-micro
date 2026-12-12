package world.willfrog.agentlangchain.extension;

import dev.langchain4j.model.chat.ChatModel;

import java.util.List;

/**
 * 一条 Run 的三阶段模型选择，由 {@link StageModelExtension} 给出或由调用方按普通配置解析。
 *
 * <p>端点名与模型名是写进规划元信息、事件与归档证明的那一组：普通 Run 用真实解析出来的名字；
 * 验收构建接管的 Run 用扩展给的固定标记，一眼看得出这条 Run 的模型回复不是真实供应商给的。</p>
 *
 * @param planningModel         规划阶段模型
 * @param executionModel        执行阶段模型
 * @param finalAnswerModel      写最终答案的模型
 * @param planningEndpointName  规划阶段端点名
 * @param planningModelName     规划阶段模型名
 * @param planningProviderOrder 规划阶段的供应商优先级
 * @param executionEndpointName 执行阶段端点名
 * @param finalAnswerEndpointName 写最终答案的端点名
 */
public record StageModelSelection(ChatModel planningModel,
                                  ChatModel executionModel,
                                  ChatModel finalAnswerModel,
                                  String planningEndpointName,
                                  String planningModelName,
                                  List<String> planningProviderOrder,
                                  String executionEndpointName,
                                  String finalAnswerEndpointName) {

    public StageModelSelection {
        planningProviderOrder = planningProviderOrder == null ? List.of() : List.copyOf(planningProviderOrder);
    }
}
