package world.willfrog.agent.platform.display;

/**
 * 工具展示名称与单行摘要的可插拔生成策略。
 *
 * <p>V1.6 默认实现 {@link RuleBasedToolDisplaySummaryGenerator} 完全由固定规则生成，
 * 不调用大模型，零外部等待时间。</p>
 */
public interface ToolDisplaySummaryGenerator {

    ToolDisplaySummaryResult generate(ToolDisplaySummaryContext context);
}
