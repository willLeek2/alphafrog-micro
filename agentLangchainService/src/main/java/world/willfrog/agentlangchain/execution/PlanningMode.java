package world.willfrog.agentlangchain.execution;

/**
 * 启动运行模式：是否需要先把用户目标拆解成多步计划。
 *
 * <p>该标识只用于页面布局与事件说明，独立于调度层的步骤执行模式
 * {@link world.willfrog.agent.workflow.PlanExecutionMode}（LINEAR / DAG / AUTO）。</p>
 */
public enum PlanningMode {

    /** 需要拆解计划或从冻结计划恢复。 */
    PLANNED("planned"),
    /** 短单句目标，直接进入单步工具循环与最终作答。 */
    DIRECT("direct");

    private final String wireValue;

    PlanningMode(String wireValue) {
        this.wireValue = wireValue;
    }

    /** 写入事件与状态响应的字符串值。 */
    public String wireValue() {
        return wireValue;
    }
}
