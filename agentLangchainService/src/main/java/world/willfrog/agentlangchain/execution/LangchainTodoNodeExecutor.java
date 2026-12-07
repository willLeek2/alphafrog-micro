package world.willfrog.agentlangchain.execution;

import dev.langchain4j.service.AiServices;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.exception.RunInterruptedException;
import world.willfrog.agent.platform.input.AgentModelInputs;
import world.willfrog.agent.platform.input.ManagedPromptAiServices;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agentlangchain.extension.ModelCallIdentity;
import world.willfrog.agentlangchain.extension.StageModelExtension;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 运行级最终回答的执行器。
 *
 * <p>本次改造删掉了第一版的单 todo 工具循环与修复回合：节点的模型回合与工具派发现在都走
 * {@link DualPoolWaitGroupNodeExecutor}，这里只保留所有节点结束后生成最终回答这一条路径。</p>
 *
 * <p>最终回答使用专用模型与端点（可以与执行阶段不同），user message 由
 * {@link LangchainTodoUserMessageBuilder#buildFinalUserPrompt} 拼装，包含用户原始目标与全部已完成
 * todo 的结果汇总；模型生成块外说明后，{@link world.willfrog.agentlangchain.finance.FinanceResultComposer}
 * 按运行编号追加服务端渲染的确定性数值结果块。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LangchainTodoNodeExecutor {

    private final AgentPromptService promptService;
    private final LangchainRunExecutionGuard executionGuard;
    /** 金融结果块与工具调用额度共用：最终回答也要计入根树口径的模型调用预算。 */
    private final world.willfrog.agentlangchain.finance.FinanceResultComposer financeResultComposer;

    @Autowired
    private RootTreeCallBudget rootTreeCallBudget;
    /** 阶段模型扩展：普通构建里什么都不接管，带预置数据的 Run 按调用身份拿脚本模型。 */
    @Autowired(required = false)
    private StageModelExtension stageModelExtension = StageModelExtension.NONE;
    @Autowired
    private AgentModelInputs modelInputs;
    @Autowired
    private AgentPromptTextReader promptReader;
    @Autowired
    private ToolPromptCatalog toolPrompts;

    /**
     * 生成最终回答。
     *
     * <p>生成前先检查运行是否已被取消——避免用户在最后一步点了取消、请求仍然发出。模型块外说明之后，
     * 服务端按运行编号查询可投影的金融记录并追加确定性三列结果块；没有记录或组合失败时原样返回
     * 模型文本，普通任务仍然成功。</p>
     *
     * @param request        当前运行请求上下文
     * @param completedTodos 所有已完成 todo 的结果列表
     * @return 面向用户的最终回答文本
     */
    public String writeFinalAnswer(LangchainWorkflowRequest request,
                                   List<LangchainCompletedTodo> completedTodos) {
        ensureRunnable(request);
        PromptText userPrompt = LangchainTodoUserMessageBuilder.buildFinalUserPrompt(
                promptService, request.getUserGoal(), completedTodos);
        LangchainFinalAnswerAiService answerService = buildFinalAnswerAiService(request, userPrompt);
        if (rootTreeCallBudget != null) {
            rootTreeCallBudget.beforeModelCall(new NodeWorkItemIdentity(
                    request.getRunId(), request.planGenerationOrDefault(),
                    "__dual_pool_final_answer__", 0, 0), "0");
        }
        // buildFinalAnswerAiService 不注入工具提供方 → 纯文本生成，不会触发工具调用。
        String modelText = answerService.answer(userPrompt.text());
        return financeResultComposer.appendFinanceResultBlock(
                request.getRunId(), request.getUserId(), modelText);
    }

    private LangchainTodoPromptModel promptModel(LangchainWorkflowRequest request, PromptText system,
                                                 PromptText user) {
        var model = stageModelExtension.bindCall(request.finalAnswerModelOrDefault(),
                () -> ModelCallIdentity.answer(request.getRunId(), request.planGenerationOrDefault()));
        return new LangchainTodoPromptModel(model, system, user,
                request.getFinalAnswerEndpointName(),
                modelInputs, toolPrompts, promptReader, rootTreeCallBudget, false, request.getRunId(),
                () -> ensureRunnable(request));
    }

    /**
     * 构建用于生成最终回答的 LC4j AiServices 实例：不注入工具提供方（不触发工具调用），
     * 使用最终回答专用模型与端点；调用前仍检查取消与暂停，防止用户在最后一步取消后请求仍然发出。
     */
    private LangchainFinalAnswerAiService buildFinalAnswerAiService(LangchainWorkflowRequest request,
                                                                    PromptText userPrompt) {
        // 写答案这一次的调用身份：哪条运行、哪一代计划。预置数据按身份发脚本回合，同一条运行重做这一次
        // （进程重启后接着写）也拿回同一份回复；不带预置数据编号的运行这一步原样返回真实模型。
        PromptText system = promptService.reactSystemPromptText();
        return ManagedPromptAiServices.withSystemMessage(AiServices.builder(LangchainFinalAnswerAiService.class)
                .chatModel(promptModel(request, system, userPrompt)), system)
                .build();
    }

    /**
     * 检查当前运行是否仍允许继续执行。存在停止原因时抛出「运行被中断」的控制信号，交给上层收尾。
     */
    private void ensureRunnable(LangchainWorkflowRequest request) {
        if (request == null) {
            return;
        }
        Optional<String> stop = executionGuard.stopReason(request.getRunId(), request.getUserId());
        if (stop.isPresent()) {
            throw new RunInterruptedException(stop.get());
        }
    }

    /**
     * 从异常里提取额度超限的结构化字段，供节点执行器把预算失败写成带数字的失败载荷。
     *
     * <p>预算服务在超限时抛 {@link RunBudgetException}，消息格式
     * {@code RUN_BUDGET_EXCEEDED:<dimension>:<actual>/<limit>}。这里逐层检查 cause 链，命中时返回
     * {@code budget_exceeded=true} 与 dimension/actual/limit/ratio 字段；不是预算异常时返回空，
     * 与原有「没有失败元数据」的行为一致。</p>
     */
    static Map<String, Object> extractBudgetFailureMetadata(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 8) {
            if (cur instanceof RunBudgetException rbe) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("budget_exceeded", true);
                meta.put("dimension", rbe.getDimension());
                meta.put("actual", rbe.getActual());
                meta.put("limit", rbe.getLimit());
                meta.put("ratio", rbe.getRatio());
                meta.put("partial", rbe.isPartial());
                return meta;
            }
            String msg = cur.getMessage();
            if (msg != null && msg.startsWith("RUN_BUDGET_EXCEEDED:")) {
                // 备用路径：上游包了一层异常时从消息里拆出维度与数字。
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("budget_exceeded", true);
                String[] parts = msg.split(":", 3);
                if (parts.length >= 2) {
                    meta.put("dimension", parts[1]);
                }
                if (parts.length >= 3) {
                    String[] ratio = parts[2].split("/");
                    if (ratio.length == 2) {
                        try {
                            long actual = Long.parseLong(ratio[0]);
                            long limit = Long.parseLong(ratio[1]);
                            meta.put("actual", actual);
                            meta.put("limit", limit);
                            meta.put("ratio", limit > 0 ? ((double) actual) / limit : 0.0);
                        } catch (NumberFormatException nfe) {
                            // 解析失败时保留维度字段，数字字段省略。
                        }
                    }
                }
                return meta;
            }
            cur = cur.getCause();
            depth++;
        }
        return null;
    }

}
