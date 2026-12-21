package world.willfrog.agent.platform.display;

/**
 * 一次工具展示摘要生成结果。
 *
 * @param displayName    中文短名，未登记工具为 null
 * @param displaySummary 单行中文摘要，无法生成时为 null
 */
public record ToolDisplaySummaryResult(String displayName, String displaySummary) {
}
