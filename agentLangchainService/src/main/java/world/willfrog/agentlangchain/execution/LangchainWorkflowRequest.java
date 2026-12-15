package world.willfrog.agentlangchain.execution;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.ChatModel;
import lombok.Builder;
import lombok.Data;
import world.willfrog.agentlangchain.extension.RunReleasePolicy;
import world.willfrog.agent.workflow.PlanDependencyCheckReport;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次工作流执行的上下文：run 身份、模型、工具目录、用户目标。
 *
 * <p>这个对象在规划完成前就会造出来，LINEAR 和 DAG 两条执行器共用。
 * 名字不再带 Linear，避免读代码的人以为它绑定了线性模式。</p>
 */
@Data
@Builder
public class LangchainWorkflowRequest {
    private String runId;
    private String userId;
    /**
     * 这条 Run 当前是第几代计划；验收预置数据按调用身份发模型回合时要带它。
     *
     * <p>不认识这个值的调用点可以不写，读的一方按 0 处理（{@link #planGenerationOrDefault()}）。</p>
     */
    private Integer planGeneration;
    /** 数据库计划中的原检查报告，检查代次和当前执行代次分别保留。 */
    private PlanDependencyCheckReport dependencyCheck;
    private String userGoal;
    private String dialogueContext;
    /** 历史正文及其中的应用指令版本，随工作流和子线程请求一起传递。 */
    private PromptText dialogueContextPrompt;
    private ChatModel model;
    private ChatModel planningModel;
    private ChatModel executionModel;
    private ChatModel finalAnswerModel;
    @Builder.Default
    private List<ToolSpecification> toolSpecifications = new ArrayList<>();
    private Integer maxTodos;
    private Integer maxToolRoundTrips;
    private Boolean webSearchEnabled;
    private Boolean codeInterpreterEnabled;
    /** 本轮允许使用的网页搜索渠道清单。 */
    @Builder.Default
    private List<String> webSearchSources = new ArrayList<>();
    /** 本轮是否开启智能检索。默认关闭，老调用点不传字段时保持历史行为。 */
    @Builder.Default
    private Boolean smartRetrievalEnabled = false;
    /** 本轮允许使用的知识库文档类型清单。 */
    @Builder.Default
    private List<String> retrievalSources = new ArrayList<>();
    /** 创建运行时的管理员标记。false 时模型说明不包含行情库查询。 */
    private Boolean marketQueryVisible;
    private String planningEndpointName;
    private String executionEndpointName;
    private String finalAnswerEndpointName;
    private String planningModelName;
    private List<String> planningProviderOrder;
    /**
     * 验收预置数据的结果放行策略会话；不带预置数据编号的 Run 为空。
     *
     * <p>这是一个不透明句柄：生产源码只知道它能在工具当场完成、直接给成员写终态那一步回答
     * 「要不要改写这条成员的成败」。走结果接收路径的后台成员自己按 Run 取同一份会话，
     * 不依赖这个字段。</p>
     */
    private RunReleasePolicy releasePolicy;

    public ChatModel planningModelOrDefault() {
        return planningModel == null ? model : planningModel;
    }

    public ChatModel executionModelOrDefault() {
        return executionModel == null ? model : executionModel;
    }

    public ChatModel finalAnswerModelOrDefault() {
        return finalAnswerModel == null ? model : finalAnswerModel;
    }

    /** 计划代际；调用点没写时按 0：预置数据 Run 一定是双池那套，代际从 0 起。 */
    public int planGenerationOrDefault() {
        return planGeneration == null ? 0 : Math.max(0, planGeneration);
    }
}
