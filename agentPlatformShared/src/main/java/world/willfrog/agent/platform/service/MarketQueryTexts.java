package world.willfrog.agent.platform.service;

/**
 * 非管理员运行对模型隐藏 queryMarketDb（管理员行情库查询工具）。
 * queryDataset（普通用户数据集统计）不隐藏，全员可见。
 * searchStock 仍保留，但说明改成不指向行情库查询的版本。
 * 管理员运行继续使用工具名对应的权威说明。
 */
public final class MarketQueryTexts {

    private MarketQueryTexts() {
    }

    public static boolean omitted(String toolName) {
        return "queryMarketDb".equals(toolName);
    }

    public static boolean rewrites(String toolName) {
        return "searchStock".equals(toolName);
    }

    public static String hiddenDescription(String toolName) {
        return PromptAuthority.shared().readAuthorityText(
                "prompts/tools/market-query-hidden/descriptions/" + toolName + ".txt");
    }

    public static String hiddenCapability(String toolName) {
        return PromptAuthority.shared().readAuthorityText(
                "prompts/tools/market-query-hidden/capabilities/" + toolName + ".txt");
    }
}
